"""
PocketCloud Protocol, E2EE Crypto (PBKDF2 120k + ECDH P-256 PFS + AES-256-GCM AAD),
Direct HTTPS with SHA-256 Certificate Pinning, MQTT-over-WSS Tunnel, Local HTTP Bridge,
and 3-Layer LAN + Same-Router Cloud Discovery (100% compatible with PocketCloud Android v1.4.0).
"""
from __future__ import annotations

import base64
import concurrent.futures
import hashlib
import hmac
import http.client
import ipaddress
import json
import os
import queue
import socket
import ssl
import struct
import threading
import time
import urllib.parse
import uuid
from dataclasses import dataclass, field
from typing import Callable, Dict, List, Optional, Tuple

import requests
from requests.adapters import HTTPAdapter
import urllib3
import websocket
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)

APP_VERSION = "1.7.0"
APP_CREDIT = "By NorthXbar"
PROTOCOL_VERSION = "1.6"
HEADER_TOKEN = "X-Cloud-Token"
DEFAULT_PORT = 8080
DISCOVERY_UDP_PORT = 45678
DISCOVERY_PROBE_TEXT = "POCKETCLOUD_DISCOVER_V1"

FRAME_REQ_CHUNK = 0x01
FRAME_RES_CHUNK = 0x02

PKT_DATA = 0x01
PKT_ACK = 0x02
PKT_CLOSE = 0x03
PKT_SERVER_SHUTDOWN = 0x04

INNER_CONTROL = 0x10
INNER_BINARY = 0x11

DEFAULT_BROKERS = [
    "wss://broker.hivemq.com:8884/mqtt",
    "wss://test.mosquitto.org:8081",
]


class CloudAuthError(Exception):
    pass


@dataclass
class ConnectionPayload:
    url: str = ""
    pin: str = ""
    name: str = "PocketCloud"
    cloud_id: str = ""
    tls_cert_sha256: str = ""


@dataclass
class DiscoveredServer:
    service_name: str
    address: str
    cloud_id: str = ""
    source: str = "Wi-Fi"
    tls_cert_sha256: str = ""


@dataclass
class ResolvedConnection:
    http_base_url: str
    mode: str
    device_name: str = ""
    bridge: Optional["LocalLoopbackHttpBridge"] = None
    tls_cert_sha256: str = ""


# ---------------------------------------------------------------------------
# TLS SHA-256 Pinning & Private-LAN TOFU Adapter (compatible with urllib3 2.x)
# ---------------------------------------------------------------------------

def normalize_fingerprint(raw: str) -> str:
    return "".join(ch for ch in (raw or "").strip().lower() if ch in "0123456789abcdef")


def is_private_or_loopback_host(host: str) -> bool:
    clean = (host or "").strip().strip("[]")
    if not clean:
        return False
    if clean.lower() == "localhost":
        return True
    try:
        addr = ipaddress.ip_address(clean)
        return addr.is_private or addr.is_loopback or addr.is_link_local
    except ValueError:
        return False


class PinnedTlsHttpAdapter(HTTPAdapter):
    """
    Enforces TLS 1.2/1.3 with strict SHA-256 certificate pinning when expected_sha256 is set,
    or Trust-On-First-Use (TOFU) for self-signed PocketCloud certificates on private LAN IPs.
    Public internet hosts without a pin use standard system/certifi CA validation.
    """

    def __init__(self, expected_sha256: str = "", allow_tofu_for_private: bool = True, **kwargs):
        self.expected_sha256 = normalize_fingerprint(expected_sha256)
        self.allow_tofu_for_private = allow_tofu_for_private
        super().__init__(**kwargs)

    def _make_ssl_context(self) -> ssl.SSLContext:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        if hasattr(ssl, "TLSVersion"):
            ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        return ctx

    def init_poolmanager(self, connections, maxsize, block=False, **pool_kwargs):
        if self.expected_sha256:
            pool_kwargs["ssl_context"] = self._make_ssl_context()
            pool_kwargs["assert_fingerprint"] = self.expected_sha256
            pool_kwargs["assert_hostname"] = False
        elif self.allow_tofu_for_private:
            pool_kwargs["ssl_context"] = self._make_ssl_context()
            pool_kwargs["assert_hostname"] = False
        return super().init_poolmanager(connections, maxsize, block=block, **pool_kwargs)

    def cert_verify(self, conn, url, verify, cert):
        parsed = urllib.parse.urlsplit(url)
        host = parsed.hostname or ""
        if self.expected_sha256:
            conn.cert_reqs = "CERT_NONE"
            conn.ca_certs = None
            conn.assert_hostname = False
            conn.assert_fingerprint = self.expected_sha256
            return
        if self.allow_tofu_for_private and is_private_or_loopback_host(host):
            conn.cert_reqs = "CERT_NONE"
            conn.ca_certs = None
            conn.assert_hostname = False
            return
        super().cert_verify(conn, url, verify, cert)


def build_tls_session(base_url: str, expected_sha256: str = "", allow_tofu_for_private: bool = True) -> requests.Session:
    session = requests.Session()
    parsed = urllib.parse.urlsplit(base_url)
    host = parsed.hostname or ""
    if is_private_or_loopback_host(host):
        session.trust_env = False
    if parsed.scheme.lower() == "https":
        if normalize_fingerprint(expected_sha256) or (allow_tofu_for_private and is_private_or_loopback_host(host)):
            adapter = PinnedTlsHttpAdapter(
                expected_sha256=expected_sha256,
                allow_tofu_for_private=allow_tofu_for_private,
            )
            session.mount("https://", adapter)
    return session


def fetch_peer_cert_sha256(host: str, port: int, timeout: float = 2.0) -> str:
    try:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        if hasattr(ssl, "TLSVersion"):
            ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        with socket.create_connection((host, port), timeout=timeout) as raw_sock:
            with ctx.wrap_socket(raw_sock, server_hostname=host) as tls_sock:
                der = tls_sock.getpeercert(binary_form=True)
                if der:
                    return hashlib.sha256(der).hexdigest().lower()
    except Exception:
        pass
    return ""


# ---------------------------------------------------------------------------
# URL / Formatting / Crypto helpers (byte-for-byte identical to Android Kotlin)
# ---------------------------------------------------------------------------

def url_encode(value: str) -> str:
    return urllib.parse.quote(value, safe="")


def url_decode(value: str) -> str:
    return urllib.parse.unquote(value)


def format_file_size(num_bytes: int) -> str:
    if num_bytes <= 0:
        return "0 B"
    units = ["B", "KB", "MB", "GB", "TB"]
    size = float(num_bytes)
    idx = 0
    while size >= 1024.0 and idx < len(units) - 1:
        size /= 1024.0
        idx += 1
    if idx == 0:
        return f"{int(size)} B"
    return f"{size:,.1f} {units[idx]}"


def normalize_cloud_code(raw: str) -> str:
    cleaned = raw.strip()
    if cleaned.lower().startswith("cloud://"):
        cleaned = cleaned[8:]
    cleaned = cleaned.replace("-", "").replace(" ", "").upper()
    return cleaned


def is_likely_cloud_code(raw: str) -> bool:
    trimmed = raw.strip()
    if trimmed.lower().startswith("cloud://"):
        code = normalize_cloud_code(trimmed)
        return 5 <= len(code) <= 16 and code.isalnum()
    if any(ch in trimmed for ch in ("://", ".", ":", "/")):
        return False
    code = normalize_cloud_code(trimmed)
    return 5 <= len(code) <= 12 and code.isalnum()


def format_cloud_code_display(code: str) -> str:
    clean = normalize_cloud_code(code)
    if len(clean) == 6:
        return f"{clean[:3]}-{clean[3:]}"
    return clean


def normalize_base_url(raw: str) -> str:
    trimmed = raw.strip().rstrip("/")
    if not trimmed.lower().startswith(("http://", "https://")):
        trimmed = "https://" + trimmed
    lower = trimmed.lower()
    if lower.startswith("https://") or lower.startswith("http://"):
        scheme = "https" if lower.startswith("https://") else "http"
        host_part = trimmed[len(scheme) + 3 :]
        if "/" not in host_part and ":" not in host_part:
            try:
                ipaddress.IPv4Address(host_part)
                return f"{scheme}://{host_part}:{DEFAULT_PORT}"
            except ValueError:
                pass
    return trimmed


def parse_connection_link(raw: str) -> Optional[ConnectionPayload]:
    trimmed = raw.strip()
    if trimmed.lower().startswith("pocketcloud://connect?"):
        query = trimmed.split("?", 1)[1]
        params = {}
        for pair in query.split("&"):
            if not pair:
                continue
            if "=" in pair:
                k, v = pair.split("=", 1)
                params[url_decode(k)] = url_decode(v)
            else:
                params[url_decode(pair)] = ""
        url = params.get("url", "").strip().rstrip("/")
        pin = params.get("pin", "").strip()
        name = params.get("name", "").strip() or "PocketCloud"
        cloud_id = params.get("cid", "").strip()
        fp = normalize_fingerprint(params.get("fp", ""))
        if not url and not cloud_id:
            return None
        return ConnectionPayload(url=url, pin=pin, name=name, cloud_id=cloud_id, tls_cert_sha256=fp)
    if trimmed.startswith("{"):
        try:
            data = json.loads(trimmed)
            return ConnectionPayload(
                url=str(data.get("url", "")).strip().rstrip("/"),
                pin=str(data.get("pin", "")).strip(),
                name=str(data.get("name", "PocketCloud")).strip() or "PocketCloud",
                cloud_id=str(data.get("cloudId", "")).strip(),
                tls_cert_sha256=normalize_fingerprint(str(data.get("tlsCertSha256", ""))),
            )
        except Exception:
            return None
    return None


def sha256_hex(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def room_topic_hash(cloud_code: str) -> str:
    clean = normalize_cloud_code(cloud_code)
    return sha256_hex(f"pocketcloud-room-v1:{clean}")[:32]


def wan_topic_hash(public_ipv4: str) -> str:
    return sha256_hex(f"pocketcloud-wan-v1:{public_ipv4.strip()}")[:24]


def derive_aes_key(cloud_code: str, pin: str) -> bytes:
    clean = normalize_cloud_code(cloud_code)
    salt = f"pocketcloud-e2ee-v2:{clean}".encode("utf-8")
    effective_pass = (pin.strip() or "NOPIN").encode("utf-8")
    return hashlib.pbkdf2_hmac("sha256", effective_pass, salt, 120_000, dklen=32)


def generate_ecdh_keypair() -> Tuple[ec.EllipticCurvePrivateKey, bytes]:
    """Generates an ephemeral secp256r1 (P-256) keypair and returns (private_key, x509_spki_der)."""
    priv = ec.generate_private_key(ec.SECP256R1())
    pub_der = priv.public_key().public_bytes(
        encoding=serialization.Encoding.DER,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    return priv, pub_der


def derive_ecdh_session_key(
    own_private_key: ec.EllipticCurvePrivateKey,
    peer_public_key_der: bytes,
    auth_key: bytes,
    session_id: str,
) -> bytes:
    """
    Derives a per-session Forward-Secret AES-256 key via ECDH(P-256) + HKDF-SHA256.
    Byte-for-byte identical to Android CloudCrypto.deriveEcdhSessionKey.
    """
    peer_pub = serialization.load_der_public_key(peer_public_key_der)
    shared_secret = own_private_key.exchange(ec.ECDH(), peer_pub)
    prk = hmac.new(auth_key, shared_secret, hashlib.sha256).digest()
    info = f"pocketcloud-pfs-v1:{session_id}".encode("utf-8") + b"\x01"
    return hmac.new(prk, info, hashlib.sha256).digest()


def encrypt_aes_gcm(key: bytes, plaintext: bytes, aad: Optional[bytes] = None) -> bytes:
    iv = os.urandom(12)
    ct = AESGCM(key).encrypt(iv, plaintext, aad if aad else None)
    return iv + ct


def decrypt_aes_gcm(key: bytes, packet: bytes, aad: Optional[bytes] = None) -> bytes:
    if len(packet) <= 28:
        raise ValueError("Ciphertext too short")
    iv = packet[:12]
    return AESGCM(key).decrypt(iv, packet[12:], aad if aad else None)


# ---------------------------------------------------------------------------
# Public WAN IPv4 resolver (STUN + HTTPS fallback for Same-Router Discovery)
# ---------------------------------------------------------------------------

def resolve_public_ipv4(timeout: float = 2.0) -> Optional[str]:
    stun_hosts = [("stun.l.google.com", 19302), ("stun.cloudflare.com", 3478)]
    for host, port in stun_hosts:
        try:
            ip = _query_stun_ipv4(host, port, timeout)
            if ip:
                return ip
        except Exception:
            pass
    for url in ("https://api.ipify.org", "https://checkip.amazonaws.com"):
        try:
            resp = requests.get(url, timeout=timeout)
            if resp.status_code == 200:
                candidate = resp.text.strip()
                ipaddress.IPv4Address(candidate)
                return candidate
        except Exception:
            pass
    return None


def _query_stun_ipv4(host: str, port: int, timeout: float) -> Optional[str]:
    infos = socket.getaddrinfo(host, port, socket.AF_INET, socket.SOCK_DGRAM)
    if not infos:
        return None
    target = infos[0][4]
    tx_id = os.urandom(12)
    req = struct.pack("!HHI", 0x0001, 0x0000, 0x2112A442) + tx_id
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.settimeout(timeout)
        sock.sendto(req, target)
        data, _ = sock.recvfrom(512)
    if len(data) < 20 or data[0:2] != b"\x01\x01":
        return None
    msg_len = struct.unpack("!H", data[2:4])[0]
    idx = 20
    end = min(len(data), 20 + msg_len)
    while idx + 4 <= end:
        attr_type, attr_len = struct.unpack("!HH", data[idx : idx + 4])
        val_start = idx + 4
        if val_start + attr_len > end:
            break
        if attr_type == 0x0020 and attr_len >= 8 and data[val_start + 1] == 0x01:
            b0 = data[val_start + 4] ^ 0x21
            b1 = data[val_start + 5] ^ 0x12
            b2 = data[val_start + 6] ^ 0xA4
            b3 = data[val_start + 7] ^ 0x42
            return f"{b0}.{b1}.{b2}.{b3}"
        if attr_type == 0x0001 and attr_len >= 8 and data[val_start + 1] == 0x01:
            b0, b1, b2, b3 = data[val_start + 4 : val_start + 8]
            return f"{b0}.{b1}.{b2}.{b3}"
        idx = val_start + ((attr_len + 3) & ~3)
    return None


# ---------------------------------------------------------------------------
# Pure-Python MQTT 3.1.1 over WebSocket TLS (matching Kotlin MqttWsClient)
# ---------------------------------------------------------------------------

class MqttWsClient:
    def __init__(self, ws_url: str):
        self.ws_url = ws_url
        self._ws: Optional[websocket.WebSocket] = None
        self._lock = threading.Lock()
        self._send_lock = threading.Lock()
        self._rx_buf = bytearray()
        self._subs: Dict[str, Callable[[str, bytes], None]] = {}
        self._pkt_id = 1
        self._connected = threading.Event()
        self._closed = threading.Event()
        self._rx_thread: Optional[threading.Thread] = None
        self._ping_thread: Optional[threading.Thread] = None

    @property
    def is_connected(self) -> bool:
        return self._connected.is_set() and not self._closed.is_set()

    def connect(self, timeout: float = 6.0) -> bool:
        if self._closed.is_set():
            return False
        if self._connected.is_set():
            return True
        try:
            ws = websocket.create_connection(
                self.ws_url,
                timeout=timeout,
                subprotocols=["mqtt"],
                sslopt={"cert_reqs": ssl.CERT_REQUIRED},
            )
            ws.settimeout(2.0)
            self._ws = ws
            client_id = "pc-py-" + uuid.uuid4().hex[:14]
            self._send_raw(self._encode_connect(client_id, keep_alive=30))

            self._rx_thread = threading.Thread(target=self._rx_loop, daemon=True)
            self._rx_thread.start()

            if self._connected.wait(timeout=timeout):
                self._ping_thread = threading.Thread(target=self._ping_loop, daemon=True)
                self._ping_thread.start()
                return True
            self.close()
            return False
        except Exception:
            self.close()
            return False

    def subscribe(self, topic: str, callback: Callable[[str, bytes], None]) -> None:
        with self._lock:
            self._subs[topic] = callback
        if self.is_connected:
            self._send_subscribe(topic)

    def unsubscribe(self, topic: str) -> None:
        with self._lock:
            self._subs.pop(topic, None)
        if self.is_connected:
            pkt_id = self._next_pkt_id()
            body = struct.pack("!H", pkt_id) + self._encode_utf8(topic)
            self._send_raw(self._wrap_header(0xA2, body))

    def publish(self, topic: str, payload: bytes) -> bool:
        if not self.is_connected:
            return False
        topic_bytes = self._encode_utf8(topic)
        rem = self._encode_remaining_length(len(topic_bytes) + len(payload))
        frame = bytes([0x30]) + rem + topic_bytes + payload
        return self._send_raw(frame)

    def close(self) -> None:
        if self._closed.is_set():
            return
        self._closed.set()
        self._connected.clear()
        with self._lock:
            self._subs.clear()
        ws = self._ws
        self._ws = None
        if ws is not None:
            try:
                ws.send_binary(b"\xE0\x00")
            except Exception:
                pass
            try:
                ws.close()
            except Exception:
                pass

    def _send_raw(self, data: bytes) -> bool:
        ws = self._ws
        if ws is None or self._closed.is_set():
            return False
        try:
            with self._send_lock:
                ws.send_binary(data)
            return True
        except Exception:
            return False

    def _send_subscribe(self, topic: str) -> None:
        pkt_id = self._next_pkt_id()
        body = struct.pack("!H", pkt_id) + self._encode_utf8(topic) + b"\x00"
        self._send_raw(self._wrap_header(0x82, body))

    def _ping_loop(self) -> None:
        while not self._closed.is_set():
            if self._closed.wait(20.0):
                break
            if self.is_connected:
                self._send_raw(b"\xC0\x00")

    def _rx_loop(self) -> None:
        while not self._closed.is_set():
            ws = self._ws
            if ws is None:
                break
            try:
                opcode, data = ws.recv_data()
                if opcode == websocket.ABNF.OPCODE_CLOSE:
                    break
                if opcode in (websocket.ABNF.OPCODE_BINARY, websocket.ABNF.OPCODE_TEXT) and data:
                    if isinstance(data, str):
                        data = data.encode("utf-8")
                    self._on_bytes(data)
            except websocket.WebSocketTimeoutException:
                continue
            except Exception:
                break
        self._connected.clear()

    def _on_bytes(self, chunk: bytes) -> None:
        self._rx_buf.extend(chunk)
        buf = self._rx_buf
        offset = 0
        packets: List[Tuple[int, bytes]] = []
        while offset < len(buf):
            first = buf[offset]
            mult = 1
            rem_len = 0
            idx = offset + 1
            complete = False
            while idx < len(buf):
                enc = buf[idx]
                rem_len += (enc & 127) * mult
                idx += 1
                if (enc & 128) == 0:
                    complete = True
                    break
                mult *= 128
                if mult > 128 ** 3:
                    self._rx_buf.clear()
                    return
            if not complete or idx + rem_len > len(buf):
                break
            packets.append((first, bytes(buf[idx : idx + rem_len])))
            offset = idx + rem_len
        if offset > 0:
            del buf[:offset]

        for header_byte, body in packets:
            pkt_type = (header_byte >> 4) & 0x0F
            if pkt_type == 2:  # CONNACK
                rc = body[1] if len(body) >= 2 else 1
                if rc == 0:
                    self._connected.set()
                    with self._lock:
                        topics = list(self._subs.keys())
                    for t in topics:
                        self._send_subscribe(t)
            elif pkt_type == 3:  # PUBLISH
                if len(body) < 2:
                    continue
                topic_len = struct.unpack("!H", body[0:2])[0]
                if len(body) < 2 + topic_len:
                    continue
                topic = body[2 : 2 + topic_len].decode("utf-8", errors="replace")
                qos = (header_byte >> 1) & 0x03
                payload_offset = 2 + topic_len + (2 if qos > 0 else 0)
                if len(body) < payload_offset:
                    continue
                msg = body[payload_offset:]
                with self._lock:
                    cb = self._subs.get(topic)
                if cb is not None:
                    try:
                        cb(topic, msg)
                    except Exception:
                        pass

    def _next_pkt_id(self) -> int:
        with self._lock:
            cur = self._pkt_id
            self._pkt_id = 1 if cur >= 65535 else cur + 1
            return cur

    @staticmethod
    def _encode_utf8(text: str) -> bytes:
        raw = text.encode("utf-8")
        return struct.pack("!H", len(raw)) + raw

    @staticmethod
    def _encode_remaining_length(length: int) -> bytes:
        out = bytearray()
        x = length
        while True:
            b = x % 128
            x //= 128
            if x > 0:
                b |= 128
            out.append(b)
            if x == 0:
                break
        return bytes(out)

    def _wrap_header(self, first_byte: int, body: bytes) -> bytes:
        return bytes([first_byte]) + self._encode_remaining_length(len(body)) + body

    def _encode_connect(self, client_id: str, keep_alive: int) -> bytes:
        body = (
            self._encode_utf8("MQTT")
            + bytes([0x04, 0x02])
            + struct.pack("!H", keep_alive)
            + self._encode_utf8(client_id)
        )
        return self._wrap_header(0x10, body)


# ---------------------------------------------------------------------------
# E2EE Sliding-Window Tunnel + Local 127.0.0.1 HTTP/1.1 Bridge
# ---------------------------------------------------------------------------

class EncryptedPubSubTunnel:
    MAX_WINDOW = 8

    def __init__(
        self,
        broker: MqttWsClient,
        tx_topic: str,
        rx_topic: str,
        secret_key: bytes,
        on_frame: Callable[[int, bytes], None],
        on_closed: Optional[Callable[[], None]] = None,
        on_server_shutdown: Optional[Callable[[str], None]] = None,
    ):
        self.broker = broker
        self.tx_topic = tx_topic
        self.rx_topic = rx_topic
        self._tx_aad = tx_topic.encode("utf-8")
        self._rx_aad = rx_topic.encode("utf-8")
        self.secret_key = secret_key
        self.on_frame = on_frame
        self.on_closed = on_closed
        self.on_server_shutdown = on_server_shutdown

        self._closed = threading.Event()
        self._tx_lock = threading.Lock()
        self._rx_lock = threading.Lock()
        self._next_tx_seq = 1
        self._unacked: Dict[int, Tuple[bytes, float, int]] = {}
        self._expected_rx_seq = 1
        self._out_of_order: Dict[int, Tuple[int, bytes]] = {}
        self._delivery_q: "queue.Queue[Optional[Tuple[int, bytes]]]" = queue.Queue()

        broker.subscribe(rx_topic, self._on_cipher_packet)
        threading.Thread(target=self._delivery_loop, daemon=True).start()
        threading.Thread(target=self._retransmit_loop, daemon=True).start()

    def send(self, inner_type: int, inner_bytes: bytes) -> None:
        while not self._closed.is_set():
            with self._tx_lock:
                if len(self._unacked) < self.MAX_WINDOW:
                    seq = self._next_tx_seq
                    self._next_tx_seq += 1
                    plain = bytes([PKT_DATA]) + struct.pack("!i", seq) + bytes([inner_type]) + inner_bytes
                    wire = encrypt_aes_gcm(self.secret_key, plain, self._tx_aad)
                    self._unacked[seq] = (wire, time.monotonic(), 0)
                    self.broker.publish(self.tx_topic, wire)
                    return
            time.sleep(0.015)
        raise IOError("Cloud tunnel closed")

    def _send_ack(self, seq: int) -> None:
        if self._closed.is_set():
            return
        plain = bytes([PKT_ACK]) + struct.pack("!i", seq)
        try:
            self.broker.publish(self.tx_topic, encrypt_aes_gcm(self.secret_key, plain, self._tx_aad))
        except Exception:
            pass

    def _on_cipher_packet(self, _topic: str, cipher_bytes: bytes) -> None:
        if self._closed.is_set():
            return
        try:
            plain = decrypt_aes_gcm(self.secret_key, cipher_bytes, self._rx_aad)
        except Exception:
            return
        if not plain:
            return
        pkt_type = plain[0]
        if pkt_type == PKT_ACK and len(plain) >= 5:
            ack_seq = struct.unpack("!i", plain[1:5])[0]
            with self._tx_lock:
                for k in [k for k in self._unacked if k <= ack_seq]:
                    self._unacked.pop(k, None)
        elif pkt_type == PKT_DATA and len(plain) >= 6:
            seq = struct.unpack("!i", plain[1:5])[0]
            inner_type = plain[5]
            inner_bytes = plain[6:]
            ack_to_send = -1
            with self._rx_lock:
                if seq < self._expected_rx_seq:
                    ack_to_send = self._expected_rx_seq - 1
                elif seq == self._expected_rx_seq:
                    self._delivery_q.put((inner_type, inner_bytes))
                    self._expected_rx_seq += 1
                    while self._expected_rx_seq in self._out_of_order:
                        self._delivery_q.put(self._out_of_order.pop(self._expected_rx_seq))
                        self._expected_rx_seq += 1
                    ack_to_send = self._expected_rx_seq - 1
                elif seq - self._expected_rx_seq <= self.MAX_WINDOW * 2:
                    self._out_of_order[seq] = (inner_type, inner_bytes)
            if ack_to_send >= 1:
                self._send_ack(ack_to_send)
        elif pkt_type == PKT_SERVER_SHUTDOWN:
            reason = plain[1:].decode("utf-8", errors="replace").strip() if len(plain) > 1 else ""
            if self.on_server_shutdown:
                try:
                    self.on_server_shutdown(reason or "เซิร์ฟเวอร์ปิดการทำงานแล้ว")
                except Exception:
                    pass
            self.close()
        elif pkt_type == PKT_CLOSE:
            self.close()

    def _delivery_loop(self) -> None:
        while not self._closed.is_set():
            item = self._delivery_q.get()
            if item is None:
                break
            try:
                self.on_frame(item[0], item[1])
            except Exception:
                pass

    def _retransmit_loop(self) -> None:
        while not self._closed.wait(0.7):
            now = time.monotonic()
            to_resend: List[bytes] = []
            fatal = False
            with self._tx_lock:
                for seq, (wire, sent_at, retries) in list(self._unacked.items()):
                    if now - sent_at >= 1.4:
                        if retries >= 15:
                            fatal = True
                            break
                        self._unacked[seq] = (wire, now, retries + 1)
                        to_resend.append(wire)
            if fatal:
                self.close()
                break
            for wire in to_resend:
                self.broker.publish(self.tx_topic, wire)

    def close(self) -> None:
        if self._closed.is_set():
            return
        self._closed.set()
        try:
            self.broker.publish(self.tx_topic, encrypt_aes_gcm(self.secret_key, bytes([PKT_CLOSE]), self._tx_aad))
            self.broker.unsubscribe(self.rx_topic)
        except Exception:
            pass
        self._delivery_q.put(None)
        if self.on_closed:
            self.on_closed()


class _PendingCall:
    def __init__(self) -> None:
        self.headers_event = threading.Event()
        self.headers_msg: Optional[dict] = None
        self.error: Optional[Exception] = None
        self.body_q: "queue.Queue[Optional[bytes]]" = queue.Queue(maxsize=256)


class LocalLoopbackHttpBridge:
    """
    Binds strictly to 127.0.0.1:<ephemeral_port> on Windows/Linux so standard HTTP requests
    (requests.get/post/delete) flow seamlessly over the AES-256-GCM encrypted Cloud Tunnel.
    """

    def __init__(self, session_id: str, broker: MqttWsClient, secret_key: bytes):
        self.broker = broker
        self._closed = threading.Event()
        self._pending: Dict[str, _PendingCall] = {}
        self._pending_lock = threading.Lock()
        self._server_sock: Optional[socket.socket] = None
        self.local_port = 0
        self._shutdown_cb: Optional[Callable[[str], None]] = None
        self._shutdown_reason: Optional[str] = None
        self._shutdown_fired = threading.Event()

        self.tunnel = EncryptedPubSubTunnel(
            broker=broker,
            tx_topic=f"pc/v1/s/{session_id}/c2s",
            rx_topic=f"pc/v1/s/{session_id}/s2c",
            secret_key=secret_key,
            on_frame=self._on_server_frame,
            on_closed=self._abort_all,
            on_server_shutdown=self._trigger_server_shutdown,
        )

    def _trigger_server_shutdown(self, reason: str) -> None:
        clean_reason = reason or "เซิร์ฟเวอร์ปิดการทำงานแล้ว"
        if self._shutdown_fired.is_set():
            return
        self._shutdown_fired.set()
        self._shutdown_reason = clean_reason
        self._abort_all()
        cb = self._shutdown_cb
        if cb is not None:
            try:
                cb(clean_reason)
            except Exception:
                pass
        threading.Thread(target=self.close, daemon=True).start()

    def set_on_server_shutdown(self, callback: Optional[Callable[[str], None]]) -> None:
        self._shutdown_cb = callback
        if self._shutdown_reason is not None and callback is not None:
            try:
                callback(self._shutdown_reason)
            except Exception:
                pass

    def start(self) -> int:
        ss = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        ss.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        ss.bind(("127.0.0.1", 0))
        ss.listen(64)
        self._server_sock = ss
        self.local_port = ss.getsockname()[1]
        threading.Thread(target=self._accept_loop, daemon=True).start()
        return self.local_port

    def _accept_loop(self) -> None:
        ss = self._server_sock
        while ss is not None and not self._closed.is_set():
            try:
                conn, _ = ss.accept()
            except OSError:
                break
            threading.Thread(target=self._handle_local_socket, args=(conn,), daemon=True).start()

    @staticmethod
    def _read_line(rfile, max_bytes: int = 16384) -> Optional[str]:
        raw = rfile.readline(max_bytes)
        if not raw:
            return None
        return raw.rstrip(b"\r\n").decode("utf-8", errors="replace")

    def _handle_local_socket(self, conn: socket.socket) -> None:
        req_id = uuid.uuid4().hex[:12]
        call = _PendingCall()
        with self._pending_lock:
            self._pending[req_id] = call

        try:
            conn.settimeout(90.0)
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            rfile = conn.makefile("rb", buffering=65536)

            req_line = self._read_line(rfile)
            if not req_line:
                return
            parts = req_line.split(" ")
            if len(parts) < 2:
                return
            method = parts[0].strip()
            target = parts[1].strip()
            path, _, query = target.partition("?")

            headers: Dict[str, str] = {}
            for _ in range(128):
                line = self._read_line(rfile)
                if not line:
                    break
                if ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()

            if headers.get("expect", "").lower() == "100-continue":
                conn.sendall(b"HTTP/1.1 100 Continue\r\n\r\n")

            start_ctrl = json.dumps(
                {
                    "type": "req_start",
                    "id": req_id,
                    "method": method,
                    "path": path,
                    "query": query,
                    "headers": headers,
                }
            ).encode("utf-8")
            self.tunnel.send(INNER_CONTROL, start_ctrl)

            is_chunked = "chunked" in headers.get("transfer-encoding", "").lower()
            content_len = int(headers.get("content-length", "0") or "0")
            id_bytes = req_id.encode("utf-8")

            if is_chunked:
                while True:
                    size_line = self._read_line(rfile)
                    if size_line is None:
                        break
                    chunk_size = int(size_line.split(";", 1)[0].strip(), 16)
                    if chunk_size == 0:
                        while True:
                            tr = self._read_line(rfile)
                            if not tr:
                                break
                        break
                    rem = chunk_size
                    while rem > 0:
                        chunk = rfile.read(min(48 * 1024, rem))
                        if not chunk:
                            raise IOError("Truncated chunked upload")
                        self._send_req_chunk(id_bytes, chunk)
                        rem -= len(chunk)
                    self._read_line(rfile)  # trailing CRLF
            elif content_len > 0:
                rem = content_len
                while rem > 0:
                    chunk = rfile.read(min(48 * 1024, rem))
                    if not chunk:
                        raise IOError("Truncated upload body")
                    self._send_req_chunk(id_bytes, chunk)
                    rem -= len(chunk)

            end_ctrl = json.dumps({"type": "req_end", "id": req_id}).encode("utf-8")
            self.tunnel.send(INNER_CONTROL, end_ctrl)

            if not call.headers_event.wait(timeout=45.0):
                raise IOError("หมดเวลารอการตอบกลับจากเครื่อง Server")
            if call.error is not None:
                raise call.error
            res_start = call.headers_msg or {}
            status = int(res_start.get("status", 200))
            res_headers = res_start.get("headers") or {}

            header_lines = [f"HTTP/1.1 {status} OK", "Connection: close"]
            for k, v in res_headers.items():
                if k.lower() not in ("connection", "transfer-encoding"):
                    header_lines.append(f"{k}: {v}")
            conn.sendall(("\r\n".join(header_lines) + "\r\n\r\n").encode("ascii", errors="ignore"))

            if method.upper() != "HEAD":
                while True:
                    chunk = call.body_q.get()
                    if chunk is None:
                        break
                    if chunk:
                        conn.sendall(chunk)
        except Exception:
            try:
                cancel_ctrl = json.dumps({"type": "req_cancel", "id": req_id}).encode("utf-8")
                self.tunnel.send(INNER_CONTROL, cancel_ctrl)
            except Exception:
                pass
        finally:
            with self._pending_lock:
                self._pending.pop(req_id, None)
            try:
                conn.close()
            except Exception:
                pass

    def _send_req_chunk(self, id_bytes: bytes, payload: bytes) -> None:
        frame = bytes([FRAME_REQ_CHUNK, len(id_bytes)]) + id_bytes + payload
        self.tunnel.send(INNER_BINARY, frame)

    def _on_server_frame(self, inner_type: int, data: bytes) -> None:
        if inner_type == INNER_BINARY:
            if len(data) < 3 or data[0] != FRAME_RES_CHUNK:
                return
            id_len = data[1]
            if len(data) < 2 + id_len:
                return
            req_id = data[2 : 2 + id_len].decode("utf-8", errors="ignore")
            payload = data[2 + id_len :]
            with self._pending_lock:
                call = self._pending.get(req_id)
            if call is not None and payload:
                call.body_q.put(payload)
            return

        if inner_type != INNER_CONTROL:
            return
        try:
            msg = json.loads(data.decode("utf-8"))
        except Exception:
            return
        mtype = msg.get("type")
        if mtype == "server_shutdown":
            self._trigger_server_shutdown(str(msg.get("message") or "เซิร์ฟเวอร์ปิดการทำงานแล้ว"))
            return
        req_id = msg.get("id", "")
        with self._pending_lock:
            call = self._pending.get(req_id)
        if call is None:
            return
        if mtype == "res_start":
            call.headers_msg = msg
            call.headers_event.set()
        elif mtype == "res_end":
            call.body_q.put(None)
        elif mtype == "res_error":
            call.error = IOError(msg.get("message") or "Server tunnel error")
            call.headers_event.set()
            call.body_q.put(None)

    def _abort_all(self) -> None:
        with self._pending_lock:
            calls = list(self._pending.values())
            self._pending.clear()
        for call in calls:
            call.error = IOError("Cloud tunnel disconnected")
            call.headers_event.set()
            try:
                call.body_q.put_nowait(None)
            except Exception:
                pass

    def close(self) -> None:
        if self._closed.is_set():
            return
        self._closed.set()
        if self._server_sock is not None:
            try:
                self._server_sock.close()
            except Exception:
                pass
            self._server_sock = None
        self.tunnel.close()
        self.broker.close()
        self._abort_all()


# ---------------------------------------------------------------------------
# Smart Happy-Eyeballs Cloud ID Connector & 3-Layer Desktop Auto-Discovery
# ---------------------------------------------------------------------------

def _test_direct_url(url: str, pin: str, expected_sha256: str = "", timeout: float = 1.6) -> bool:
    session = None
    try:
        headers = {HEADER_TOKEN: url_encode(pin)} if pin else {}
        session = build_tls_session(url, expected_sha256=expected_sha256, allow_tofu_for_private=True)
        resp = session.get(f"{url.rstrip('/')}/api/info", headers=headers, timeout=timeout)
        return resp.status_code == 200
    except Exception:
        return False
    finally:
        if session is not None:
            try:
                session.close()
            except Exception:
                pass


def _race_direct_urls(
    urls: List[str],
    pin: str,
    expected_sha256: str = "",
    timeout: float = 1.6,
) -> Optional[str]:
    clean = list(dict.fromkeys(u.strip().rstrip("/") for u in urls if u and u.strip()))
    if not clean:
        return None
    with concurrent.futures.ThreadPoolExecutor(max_workers=min(8, len(clean))) as pool:
        futures = {pool.submit(_test_direct_url, u, pin, expected_sha256, timeout): u for u in clean}
        for fut in concurrent.futures.as_completed(futures, timeout=timeout + 0.5):
            try:
                if fut.result():
                    return futures[fut]
            except Exception:
                pass
    return None


def connect_via_cloud_code(
    cloud_code: str,
    pin: str,
    hint_urls: Optional[List[str]] = None,
    broker_urls: Optional[List[str]] = None,
    pinned_tls_cert_sha256: str = "",
) -> ResolvedConnection:
    clean_code = normalize_cloud_code(cloud_code)
    if not clean_code:
        raise ValueError("รหัส Cloud ID ไม่ถูกต้อง")

    clean_pin_fp = normalize_fingerprint(pinned_tls_cert_sha256)
    hints = [u for u in (hint_urls or []) if u and not u.lower().startswith("cloud://")]
    if hints:
        try:
            fast = _race_direct_urls(hints, pin, expected_sha256=clean_pin_fp, timeout=1.4)
            if fast:
                mode = (
                    "Direct HTTPS (TLS Pinned)"
                    if fast.lower().startswith("https://") and clean_pin_fp
                    else ("Direct HTTPS (TLS)" if fast.lower().startswith("https://") else "Direct Wi-Fi/LAN")
                )
                return ResolvedConnection(http_base_url=fast, mode=mode, tls_cert_sha256=clean_pin_fp)
        except Exception:
            pass

    urls = broker_urls or DEFAULT_BROKERS
    connected_brokers: List[MqttWsClient] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(urls)) as pool:
        futs = [pool.submit(_connect_broker, u) for u in urls]
        for fut in concurrent.futures.as_completed(futs):
            b = fut.result()
            if b is not None:
                connected_brokers.append(b)

    if not connected_brokers:
        raise IOError("ไม่สามารถเชื่อมต่อเครือข่าย Cloud ได้ กรุณาตรวจสอบอินเทอร์เน็ต")

    client_id = uuid.uuid4().hex[:16]
    reply_topic = f"pc/v1/c/{client_id}/hello"
    room_topic = f"pc/v1/r/{room_topic_hash(clean_code)}/in"
    auth_key = derive_aes_key(clean_code, pin)
    client_ecdh_priv, client_ecdh_pub_der = generate_ecdh_keypair()

    result_event = threading.Event()
    winner_box: Dict[str, object] = {}

    def make_handler(broker_ref: MqttWsClient):
        def _on_msg(_topic: str, raw: bytes) -> None:
            if result_event.is_set():
                return
            try:
                env = json.loads(raw.decode("utf-8"))
            except Exception:
                return
            etype = env.get("type")
            if etype == "auth_error":
                winner_box["error"] = CloudAuthError(env.get("message") or "รหัส PIN ไม่ถูกต้อง")
                winner_box["broker"] = broker_ref
                result_event.set()
            elif etype == "welcome" and env.get("payloadB64"):
                try:
                    plain = decrypt_aes_gcm(auth_key, base64.b64decode(env["payloadB64"]))
                    welcome = json.loads(plain.decode("utf-8"))
                    winner_box["welcome"] = welcome
                    winner_box["broker"] = broker_ref
                    result_event.set()
                except Exception:
                    pass
        return _on_msg

    for b in connected_brokers:
        b.subscribe(reply_topic, make_handler(b))

    hello_plain = json.dumps(
        {
            "clientId": client_id,
            "ts": int(time.time() * 1000),
            "clientEcdhPubB64": base64.b64encode(client_ecdh_pub_der).decode("ascii"),
        }
    ).encode("utf-8")
    hello_env = json.dumps(
        {
            "type": "hello",
            "clientId": client_id,
            "payloadB64": base64.b64encode(encrypt_aes_gcm(auth_key, hello_plain)).decode("ascii"),
        }
    ).encode("utf-8")

    for _ in range(3):
        for b in connected_brokers:
            b.publish(room_topic, hello_env)
        if result_event.wait(timeout=2.5):
            break

    if not result_event.is_set():
        for b in connected_brokers:
            b.close()
        raise IOError(f"ไม่พบเครื่อง Server รหัส {format_cloud_code_display(clean_code)} ออนไลน์อยู่")

    winning_broker: MqttWsClient = winner_box["broker"]  # type: ignore[assignment]
    for b in connected_brokers:
        b.unsubscribe(reply_topic)
        if b is not winning_broker:
            b.close()

    if "error" in winner_box:
        winning_broker.close()
        raise winner_box["error"]  # type: ignore[misc]

    welcome = winner_box["welcome"]  # type: ignore[assignment]
    authenticated_fp = normalize_fingerprint(welcome.get("tlsCertSha256", "")) or clean_pin_fp

    direct_urls = [u for u in (welcome.get("directUrls") or []) if u not in hints]
    if direct_urls:
        try:
            direct_hit = _race_direct_urls(direct_urls, pin, expected_sha256=authenticated_fp, timeout=1.4)
            if direct_hit:
                winning_broker.close()
                mode = (
                    "Direct HTTPS (TLS Pinned)"
                    if direct_hit.lower().startswith("https://") and authenticated_fp
                    else ("Direct HTTPS (TLS)" if direct_hit.lower().startswith("https://") else "Direct Wi-Fi/LAN")
                )
                return ResolvedConnection(
                    http_base_url=direct_hit,
                    mode=mode,
                    device_name=welcome.get("deviceName", ""),
                    tls_cert_sha256=authenticated_fp,
                )
        except Exception:
            pass

    server_ecdh_b64 = welcome.get("serverEcdhPubB64", "")
    if server_ecdh_b64:
        session_key = derive_ecdh_session_key(
            own_private_key=client_ecdh_priv,
            peer_public_key_der=base64.b64decode(server_ecdh_b64),
            auth_key=auth_key,
            session_id=welcome["sessionId"],
        )
    else:
        session_key = auth_key

    bridge = LocalLoopbackHttpBridge(
        session_id=welcome["sessionId"],
        broker=winning_broker,
        secret_key=session_key,
    )
    bridge.start()
    return ResolvedConnection(
        http_base_url=f"http://127.0.0.1:{bridge.local_port}",
        mode="Cloud Tunnel (E2EE + PFS)",
        device_name=welcome.get("deviceName", ""),
        bridge=bridge,
        tls_cert_sha256=authenticated_fp,
    )


def _connect_broker(ws_url: str) -> Optional[MqttWsClient]:
    client = MqttWsClient(ws_url)
    return client if client.connect(timeout=5.0) else None


def get_local_ipv4_address() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
            if ip and not ip.startswith("127."):
                return ip
    except Exception:
        pass
    try:
        return socket.gethostbyname(socket.gethostname())
    except Exception:
        return ""


def discover_servers(
    on_found: Callable[[DiscoveredServer], None],
    stop_event: Optional[threading.Event] = None,
) -> List[DiscoveredServer]:
    """
    Runs 3-layer Desktop discovery concurrently:
    1) UDP broadcast probe on port 45678
    2) Fast parallel LAN /24 TCP + HTTPS /api/ping scan
    3) Same-Router Cloud WAN Auto-Discovery (finds AP-isolated Android phones!)
    """
    found_lock = threading.Lock()
    found_list: List[DiscoveredServer] = []

    def emit(server: DiscoveredServer) -> None:
        with found_lock:
            clean_cid = normalize_cloud_code(server.cloud_id)
            for idx, existing in enumerate(found_list):
                if existing.address.lower() == server.address.lower() or (
                    clean_cid and normalize_cloud_code(existing.cloud_id) == clean_cid
                ):
                    new_is_direct = server.address.lower().startswith(("https://", "http://"))
                    old_is_direct = existing.address.lower().startswith(("https://", "http://"))
                    if not old_is_direct and new_is_direct:
                        merged = DiscoveredServer(
                            service_name=server.service_name,
                            address=server.address,
                            cloud_id=server.cloud_id or existing.cloud_id,
                            source=server.source,
                            tls_cert_sha256=server.tls_cert_sha256 or existing.tls_cert_sha256,
                        )
                        found_list[idx] = merged
                        on_found(merged)
                    return
            found_list.append(server)
        on_found(server)

    local_ip = get_local_ipv4_address()

    def _udp_probe() -> None:
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                sock.settimeout(0.8)
                targets = ["255.255.255.255", "127.0.0.1"]
                if local_ip and "." in local_ip:
                    targets.insert(0, local_ip.rsplit(".", 1)[0] + ".255")
                probe = DISCOVERY_PROBE_TEXT.encode("utf-8")
                for _ in range(2):
                    if stop_event and stop_event.is_set():
                        return
                    for t in targets:
                        try:
                            sock.sendto(probe, (t, DISCOVERY_UDP_PORT))
                        except Exception:
                            pass
                    deadline = time.monotonic() + 1.0
                    while time.monotonic() < deadline:
                        if stop_event and stop_event.is_set():
                            return
                        try:
                            data, addr = sock.recvfrom(1024)
                            beacon = json.loads(data.decode("utf-8"))
                            if beacon.get("app") == "PocketCloud" and int(beacon.get("port", 0)) > 0:
                                use_tls = bool(beacon.get("tls", True))
                                scheme = "https" if use_tls else "http"
                                fp = normalize_fingerprint(beacon.get("tlsCertSha256", ""))
                                emit(
                                    DiscoveredServer(
                                        service_name=beacon.get("deviceName") or f"PocketCloud ({addr[0]})",
                                        address=f"{scheme}://{addr[0]}:{beacon['port']}",
                                        cloud_id=beacon.get("cloudId", ""),
                                        source="Wi-Fi HTTPS (UDP)" if use_tls else "Wi-Fi (UDP)",
                                        tls_cert_sha256=fp,
                                    )
                                )
                        except socket.timeout:
                            break
                        except Exception:
                            pass
        except Exception:
            pass

    def _lan_scan() -> None:
        candidates = ["127.0.0.1"]
        if local_ip and local_ip.startswith(("192.168.", "10.", "172.")):
            prefix = local_ip.rsplit(".", 1)[0]
            candidates.append(f"{prefix}.1")
            for host_num in range(2, 255):
                ip = f"{prefix}.{host_num}"
                if ip != local_ip:
                    candidates.append(ip)

        def _probe_host(ip: str) -> None:
            if stop_event and stop_event.is_set():
                return
            try:
                with socket.create_connection((ip, DEFAULT_PORT), timeout=0.55):
                    pass
            except Exception:
                return
            schemes = ("https", "http") if ip == "127.0.0.1" else ("https",)
            for scheme in schemes:
                sess = None
                try:
                    base = f"{scheme}://{ip}:{DEFAULT_PORT}"
                    sess = build_tls_session(base, allow_tofu_for_private=True)
                    resp = sess.get(f"{base}/api/ping", timeout=1.2)
                    if resp.status_code == 200:
                        data = resp.json()
                        if data.get("ok") and data.get("app") == "PocketCloud":
                            fp = fetch_peer_cert_sha256(ip, DEFAULT_PORT, timeout=1.0) if scheme == "https" else ""
                            emit(
                                DiscoveredServer(
                                    service_name=data.get("deviceName") or f"PocketCloud ({ip})",
                                    address=base,
                                    source="เครื่องเดียวกัน (TLS)" if ip == "127.0.0.1" else "Wi-Fi HTTPS (LAN Scan)",
                                    tls_cert_sha256=fp,
                                )
                            )
                            return
                except Exception:
                    pass
                finally:
                    if sess is not None:
                        try:
                            sess.close()
                        except Exception:
                            pass

        with concurrent.futures.ThreadPoolExecutor(max_workers=32) as pool:
            futs = [pool.submit(_probe_host, ip) for ip in candidates]
            concurrent.futures.wait(futs, timeout=4.5)

    def _wan_cloud_discover() -> None:
        wan_ip = resolve_public_ipv4(timeout=2.0)
        if not wan_ip:
            return
        wan_hash = wan_topic_hash(wan_ip)
        probe_topic = f"pc/v1/wan/{wan_hash}/probe"
        announce_topic = f"pc/v1/wan/{wan_hash}/announce"
        client = MqttWsClient(DEFAULT_BROKERS[0])
        if not client.connect(timeout=4.0):
            return
        try:
            def _on_announce(_topic: str, raw: bytes) -> None:
                try:
                    beacon = json.loads(raw.decode("utf-8"))
                    code = beacon.get("cloudCode", "")
                    if beacon.get("app") == "PocketCloud" and code:
                        emit(
                            DiscoveredServer(
                                service_name=beacon.get("deviceName") or "PocketCloud",
                                address=format_cloud_code_display(code),
                                cloud_id=code,
                                source="Cloud (Wi-Fi เดียวกัน)",
                            )
                        )
                except Exception:
                    pass

            client.subscribe(announce_topic, _on_announce)
            client.publish(probe_topic, b"PROBE")
            deadline = time.monotonic() + 3.2
            while time.monotonic() < deadline:
                if stop_event and stop_event.is_set():
                    break
                time.sleep(0.15)
        finally:
            client.close()

    threads = [
        threading.Thread(target=_udp_probe, daemon=True),
        threading.Thread(target=_lan_scan, daemon=True),
        threading.Thread(target=_wan_cloud_discover, daemon=True),
    ]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=5.5)
    return found_list
