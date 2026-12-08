"""
PocketCloud PC Server Networking Layer:
- Pure-Python MQTT 3.1.1 over WebSocket TLS (with auto-reconnect)
- Reliable sliding-window EncryptedPubSubTunnel (AES-256-GCM + Topic AAD)
- CloudSignalingServer (Cloud ID E2EE + Ephemeral ECDH P-256 PFS + Rate Limiter + Same-WAN Presence)
- LanDiscoveryBeacon (UDP port 45678 responder + 2.5s LAN broadcast with TLS SHA-256 fingerprint)
- MdnsAdvertiser (_pocketcloud._tcp.local. via zeroconf, optional)
- RelayTunnelClient (optional Custom Relay WebSocket tunnel compatible with relay-server/server.js)
- PocketCloudServerController (orchestrates all components + pinned HTTPS loopback self-diagnostics)
"""
from __future__ import annotations

import base64
import hashlib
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

import websocket

from pocketcloud_server_core import (
    DEFAULT_PORT,
    DISCOVERY_PROBE_TEXT,
    DISCOVERY_UDP_PORT,
    FRAME_REQ_CHUNK,
    FRAME_RES_CHUNK,
    NSD_SERVICE_TYPE,
    CloudHttpRequest,
    CloudRequestHandler,
    EmbeddedHttpsServer,
    LocalDiskCloudStorage,
    ServerConfig,
    TlsIdentity,
    build_connection_link,
    create_server_ssl_context,
    decrypt_aes_gcm,
    derive_aes_key,
    derive_ecdh_session_key,
    encrypt_aes_gcm,
    ensure_tls_identity,
    format_cloud_code_display,
    format_file_size,
    generate_ecdh_keypair,
    get_local_ipv4_addresses,
    normalize_cloud_code,
    normalize_fingerprint,
    resolve_public_ipv4,
    room_topic_hash,
    url_encode,
    wan_topic_hash,
)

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


# ---------------------------------------------------------------------------
# Pure-Python MQTT 3.1.1 over WebSocket TLS (with auto-reconnect)
# ---------------------------------------------------------------------------

class MqttWsClient:
    def __init__(self, ws_url: str, auto_reconnect: bool = True):
        self.ws_url = ws_url
        self.auto_reconnect = auto_reconnect
        self._ws: Optional[websocket.WebSocket] = None
        self._lock = threading.Lock()
        self._send_lock = threading.Lock()
        self._rx_buf = bytearray()
        self._subs: Dict[str, Callable[[str, bytes], None]] = {}
        self._pkt_id = 1
        self._connected = threading.Event()
        self._closed = threading.Event()
        self._client_id = "pc-srv-" + uuid.uuid4().hex[:14]

    @property
    def is_connected(self) -> bool:
        return self._connected.is_set() and not self._closed.is_set()

    def connect(self, timeout: float = 6.0) -> bool:
        if self._closed.is_set():
            return False
        if self._connected.is_set():
            return True
        ok = self._open_once(timeout)
        if self.auto_reconnect and not self._closed.is_set():
            threading.Thread(target=self._maintenance_loop, daemon=True).start()
        return ok

    def _open_once(self, timeout: float = 6.0) -> bool:
        if self._closed.is_set():
            return False
        self._connected.clear()
        self._rx_buf.clear()
        try:
            ws = websocket.create_connection(
                self.ws_url,
                timeout=timeout,
                subprotocols=["mqtt"],
                sslopt={"cert_reqs": ssl.CERT_REQUIRED},
            )
            ws.settimeout(2.0)
            self._ws = ws
            self._send_raw(self._encode_connect(self._client_id, keep_alive=30))
            threading.Thread(target=self._rx_loop, args=(ws,), daemon=True).start()
            return self._connected.wait(timeout=timeout)
        except Exception:
            self._close_ws_only()
            return False

    def _maintenance_loop(self) -> None:
        last_ping = time.monotonic()
        while not self._closed.wait(2.0):
            if self.is_connected:
                if time.monotonic() - last_ping >= 20.0:
                    last_ping = time.monotonic()
                    self._send_raw(b"\xC0\x00")
            else:
                if not self._closed.is_set():
                    self._open_once(timeout=6.0)
                    last_ping = time.monotonic()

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

    def _close_ws_only(self) -> None:
        self._connected.clear()
        ws = self._ws
        self._ws = None
        if ws is not None:
            try:
                ws.close()
            except Exception:
                pass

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
            self._connected.clear()
            return False

    def _send_subscribe(self, topic: str) -> None:
        pkt_id = self._next_pkt_id()
        body = struct.pack("!H", pkt_id) + self._encode_utf8(topic) + b"\x00"
        self._send_raw(self._wrap_header(0x82, body))

    def _rx_loop(self, ws: websocket.WebSocket) -> None:
        while not self._closed.is_set() and self._ws is ws:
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
        if self._ws is ws:
            self._close_ws_only()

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
# E2EE Sliding-Window Tunnel (AES-256-GCM + Topic AAD)
# ---------------------------------------------------------------------------

class EncryptedPubSubTunnel:
    MAX_WINDOW = 8

    def __init__(
        self,
        broker,
        tx_topic: str,
        rx_topic: str,
        secret_key: bytes,
        on_frame: Callable[[int, bytes], None],
        on_closed: Optional[Callable[[], None]] = None,
    ):
        self.broker = broker
        self.tx_topic = tx_topic
        self.rx_topic = rx_topic
        self._tx_aad = tx_topic.encode("utf-8")
        self._rx_aad = rx_topic.encode("utf-8")
        self.secret_key = secret_key
        self.on_frame = on_frame
        self.on_closed = on_closed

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

    def send_server_shutdown(self, reason: str = "เซิร์ฟเวอร์ปิดการทำงานแล้ว") -> None:
        if self._closed.is_set():
            return
        try:
            plain = bytes([PKT_SERVER_SHUTDOWN]) + reason.encode("utf-8")
            self.broker.publish(self.tx_topic, encrypt_aes_gcm(self.secret_key, plain, self._tx_aad))
        except Exception:
            pass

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
                        if retries >= 25:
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


class _QueueBodyStream:
    """Thread-safe queue-backed body reader for tunneled HTTP uploads."""

    def __init__(self) -> None:
        self._q: "queue.Queue[Optional[bytes]]" = queue.Queue(maxsize=256)
        self._buf = bytearray()
        self._eof = False
        self._error: Optional[Exception] = None

    def push(self, chunk: bytes) -> None:
        if chunk and not self._eof:
            self._q.put(chunk)

    def finish(self) -> None:
        if not self._eof:
            self._eof = True
            try:
                self._q.put_nowait(None)
            except Exception:
                pass

    def abort(self, err: Exception) -> None:
        self._error = err
        self.finish()

    def read(self, n: int) -> bytes:
        while not self._buf:
            if self._error is not None:
                raise self._error
            if self._eof and self._q.empty():
                return b""
            item = self._q.get()
            if item is None:
                if self._error is not None:
                    raise self._error
                return b""
            self._buf.extend(item)
        out = bytes(self._buf[:n])
        del self._buf[:n]
        return out


# ---------------------------------------------------------------------------
# CloudSignalingServer + ServerTunnelSession (100% compatible with Android)
# ---------------------------------------------------------------------------

class ServerTunnelSession:
    def __init__(
        self,
        session_id: str,
        broker,
        secret_key: bytes,
        handler: CloudRequestHandler,
        on_dispose: Callable[[], None],
    ):
        self.session_id = session_id
        self.handler = handler
        self.on_dispose = on_dispose
        self._streams_lock = threading.Lock()
        self._streams: Dict[str, _QueueBodyStream] = {}
        self._cancelled: Dict[str, threading.Event] = {}

        self.tunnel = EncryptedPubSubTunnel(
            broker=broker,
            tx_topic=f"pc/v1/s/{session_id}/s2c",
            rx_topic=f"pc/v1/s/{session_id}/c2s",
            secret_key=secret_key,
            on_frame=self._on_frame,
            on_closed=self._cleanup_all,
        )

    def _on_frame(self, inner_type: int, data: bytes) -> None:
        if inner_type == INNER_BINARY:
            if len(data) < 3 or data[0] != FRAME_REQ_CHUNK:
                return
            id_len = data[1]
            if len(data) < 2 + id_len:
                return
            req_id = data[2 : 2 + id_len].decode("utf-8", errors="ignore")
            payload = data[2 + id_len :]
            with self._streams_lock:
                stream = self._streams.get(req_id)
            if stream is not None and payload:
                stream.push(payload)
            return

        if inner_type != INNER_CONTROL:
            return
        try:
            msg = json.loads(data.decode("utf-8"))
        except Exception:
            return
        mtype = msg.get("type")
        req_id = msg.get("id", "")
        if mtype == "req_start":
            body_stream = _QueueBodyStream()
            cancel_ev = threading.Event()
            with self._streams_lock:
                self._streams[req_id] = body_stream
                self._cancelled[req_id] = cancel_ev
            threading.Thread(
                target=self._run_request,
                args=(msg, body_stream, cancel_ev),
                daemon=True,
            ).start()
        elif mtype == "req_end":
            with self._streams_lock:
                stream = self._streams.get(req_id)
            if stream is not None:
                stream.finish()
        elif mtype == "req_cancel":
            with self._streams_lock:
                ev = self._cancelled.get(req_id)
                stream = self._streams.pop(req_id, None)
            if ev is not None:
                ev.set()
            if stream is not None:
                stream.abort(IOError("Client cancelled"))

    def _run_request(self, msg: dict, body_stream: _QueueBodyStream, cancel_ev: threading.Event) -> None:
        req_id = msg.get("id", "")
        try:
            raw_headers = msg.get("headers") or {}
            lower_headers = {str(k).lower(): str(v) for k, v in raw_headers.items()}
            try:
                content_len = int(lower_headers.get("content-length", "-1") or "-1")
            except ValueError:
                content_len = -1
            http_req = CloudHttpRequest(
                method=str(msg.get("method", "GET")),
                path=str(msg.get("path", "/")),
                query=str(msg.get("query", "")),
                headers=lower_headers,
                content_length=content_len,
                body_reader=body_stream.read,
                remote_address="cloud-tunnel",
            )
            resp = self.handler.handle(http_req)
            try:
                out_headers = dict(resp.headers)
                if resp.content_length >= 0:
                    out_headers["Content-Length"] = str(resp.content_length)
                res_start = json.dumps(
                    {
                        "type": "res_start",
                        "id": req_id,
                        "status": resp.status,
                        "headers": out_headers,
                    }
                ).encode("utf-8")
                self.tunnel.send(INNER_CONTROL, res_start)

                if http_req.method.upper() != "HEAD":
                    id_bytes = req_id.encode("utf-8")
                    if resp.body_bytes is not None:
                        data = resp.body_bytes
                        offset = 0
                        while offset < len(data) and not cancel_ev.is_set():
                            chunk = data[offset : offset + 48 * 1024]
                            offset += len(chunk)
                            frame = bytes([FRAME_RES_CHUNK, len(id_bytes)]) + id_bytes + chunk
                            self.tunnel.send(INNER_BINARY, frame)
                    elif resp.body_stream is not None:
                        rem = resp.bytes_to_send
                        while rem > 0 and not cancel_ev.is_set():
                            chunk = resp.body_stream.read(min(48 * 1024, rem))
                            if not chunk:
                                break
                            rem -= len(chunk)
                            frame = bytes([FRAME_RES_CHUNK, len(id_bytes)]) + id_bytes + chunk
                            self.tunnel.send(INNER_BINARY, frame)
                            self.handler.on_bytes_transferred(len(chunk))

                if not cancel_ev.is_set():
                    res_end = json.dumps({"type": "res_end", "id": req_id}).encode("utf-8")
                    self.tunnel.send(INNER_CONTROL, res_end)
            finally:
                resp.close()
        except Exception as exc:
            try:
                err_ctrl = json.dumps({"type": "res_error", "id": req_id, "message": str(exc)}).encode("utf-8")
                self.tunnel.send(INNER_CONTROL, err_ctrl)
            except Exception:
                pass
        finally:
            with self._streams_lock:
                st = self._streams.pop(req_id, None)
                self._cancelled.pop(req_id, None)
            if st is not None:
                st.finish()

    def _cleanup_all(self) -> None:
        with self._streams_lock:
            for ev in self._cancelled.values():
                ev.set()
            for st in self._streams.values():
                st.abort(IOError("Tunnel closed"))
            self._streams.clear()
            self._cancelled.clear()
        self.on_dispose()

    def notify_shutdown(self, reason: str = "เซิร์ฟเวอร์ปิดการทำงานแล้ว") -> None:
        self.tunnel.send_server_shutdown(reason)
        try:
            ctrl = json.dumps({"type": "server_shutdown", "message": reason}).encode("utf-8")
            self.tunnel.send(INNER_CONTROL, ctrl)
        except Exception:
            pass

    def close(self) -> None:
        self.tunnel.close()


class CloudSignalingServer:
    def __init__(
        self,
        cloud_code_provider: Callable[[], str],
        pin_provider: Callable[[], str],
        device_name_provider: Callable[[], str],
        direct_urls_provider: Callable[[], List[str]],
        handler: CloudRequestHandler,
        tls_cert_sha256_provider: Callable[[], str] = lambda: "",
        broker_factory: Optional[Callable[[], List]] = None,
        wan_ip_provider: Callable[[], Optional[str]] = resolve_public_ipv4,
        on_status_changed: Callable[[bool, str], None] = lambda _ok, _msg: None,
    ):
        self.cloud_code_provider = cloud_code_provider
        self.pin_provider = pin_provider
        self.device_name_provider = device_name_provider
        self.direct_urls_provider = direct_urls_provider
        self.handler = handler
        self.tls_cert_sha256_provider = tls_cert_sha256_provider
        self.broker_factory = broker_factory or (lambda: [MqttWsClient(u, auto_reconnect=True) for u in DEFAULT_BROKERS])
        self.wan_ip_provider = wan_ip_provider
        self.on_status_changed = on_status_changed

        self._stop_ev = threading.Event()
        self._brokers: List = []
        self._sessions_lock = threading.Lock()
        self._sessions: Dict[str, ServerTunnelSession] = {}
        self._auth_lock = threading.Lock()
        self._client_auth: Dict[str, Tuple[int, float, float]] = {}
        self._global_auth: Tuple[int, float, float] = (0, 0.0, 0.0)

    def start(self) -> None:
        self._stop_ev.clear()
        code = normalize_cloud_code(self.cloud_code_provider())
        if not code:
            self.on_status_changed(False, "ไม่มีรหัส Cloud ID")
            return
        self.on_status_changed(False, f"กำลังลงทะเบียนรหัส Cloud ID {format_cloud_code_display(code)}...")
        threading.Thread(target=self._run, args=(code,), daemon=True).start()

    def _run(self, code: str) -> None:
        brokers = self.broker_factory()
        self._brokers = brokers
        room_topic = f"pc/v1/r/{room_topic_hash(code)}/in"

        def _connect_one(b) -> None:
            b.subscribe(room_topic, lambda _t, raw, br=b: self._handle_signaling(br, code, raw))
            b.connect(6.0)

        threads = [threading.Thread(target=_connect_one, args=(b,), daemon=True) for b in brokers]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=7.0)

        if self._stop_ev.is_set():
            return

        if any(b.is_connected for b in brokers):
            self.on_status_changed(
                True,
                f"พร้อมใช้งานข้ามเน็ต (E2EE + PFS) • Cloud ID: {format_cloud_code_display(code)}",
            )
        else:
            self.on_status_changed(False, "ยังไม่สามารถเชื่อมเครือข่าย Cloud ได้ (ใช้งาน Wi-Fi/LAN ได้ตามปกติ)")

        # Same-WAN Presence Beacon (defeats AP Isolation / 2.4G-5G split!)
        wan_ip = None
        try:
            wan_ip = self.wan_ip_provider()
        except Exception:
            pass
        if wan_ip and not self._stop_ev.is_set():
            wan_hash = wan_topic_hash(wan_ip)
            probe_topic = f"pc/v1/wan/{wan_hash}/probe"
            announce_topic = f"pc/v1/wan/{wan_hash}/announce"
            for b in brokers:
                b.subscribe(probe_topic, lambda _t, _raw, br=b: self._publish_wan([br], announce_topic, code))
            while not self._stop_ev.is_set():
                self._publish_wan(brokers, announce_topic, code)
                if self._stop_ev.wait(8.0):
                    break

    def _publish_wan(self, target_brokers: List, topic: str, code: str) -> None:
        payload = json.dumps(
            {
                "app": "PocketCloud",
                "cloudCode": code,
                "deviceName": self.device_name_provider(),
                "ts": int(time.time() * 1000),
            }
        ).encode("utf-8")
        for b in target_brokers:
            if b.is_connected:
                b.publish(topic, payload)

    def _is_locked(self, client_id: str) -> bool:
        now = time.monotonic()
        with self._auth_lock:
            if self._global_auth[2] > now:
                return True
            entry = self._client_auth.get(client_id)
            return bool(entry and entry[2] > now)

    def _record_failure(self, client_id: str) -> None:
        now = time.monotonic()
        with self._auth_lock:
            gc, gw, gl = self._global_auth
            if now - gw > 60.0:
                gc, gw = 0, now
            gc += 1
            if gc >= 20:
                gl = now + 60.0
            self._global_auth = (gc, gw, gl)

            c, w, l = self._client_auth.get(client_id, (0, now, 0.0))
            if now - w > 60.0:
                c, w = 0, now
            c += 1
            if c >= 5:
                l = now + 60.0
            self._client_auth[client_id] = (c, w, l)

    def _handle_signaling(self, broker, code: str, raw: bytes) -> None:
        try:
            env = json.loads(raw.decode("utf-8"))
        except Exception:
            return
        if env.get("type") != "hello":
            return
        client_id = str(env.get("clientId") or "").strip()
        payload_b64 = str(env.get("payloadB64") or "").strip()
        if not client_id or not payload_b64:
            return
        reply_topic = f"pc/v1/c/{client_id}/hello"

        if self._is_locked(client_id):
            err_env = json.dumps(
                {
                    "type": "auth_error",
                    "clientId": client_id,
                    "message": "ใส่รหัส PIN ผิดหลายครั้งเกินไป กรุณารอ 60 วินาทีแล้วลองใหม่",
                }
            ).encode("utf-8")
            broker.publish(reply_topic, err_env)
            return

        auth_key = derive_aes_key(code, self.pin_provider())
        try:
            plain = decrypt_aes_gcm(auth_key, base64.b64decode(payload_b64))
            hello = json.loads(plain.decode("utf-8"))
        except Exception:
            self._record_failure(client_id)
            err_env = json.dumps(
                {
                    "type": "auth_error",
                    "clientId": client_id,
                    "message": "รหัส PIN ไม่ถูกต้อง",
                }
            ).encode("utf-8")
            broker.publish(reply_topic, err_env)
            return

        if hello.get("clientId") != client_id:
            return
        with self._auth_lock:
            self._client_auth.pop(client_id, None)

        session_id = uuid.uuid4().hex[:20]
        server_ecdh_pub_b64 = ""
        client_ecdh_b64 = str(hello.get("clientEcdhPubB64") or "").strip()
        if client_ecdh_b64:
            try:
                srv_priv, srv_pub_der = generate_ecdh_keypair()
                server_ecdh_pub_b64 = base64.b64encode(srv_pub_der).decode("ascii")
                session_key = derive_ecdh_session_key(
                    own_private_key=srv_priv,
                    peer_public_key_der=base64.b64decode(client_ecdh_b64),
                    auth_key=auth_key,
                    session_id=session_id,
                )
            except Exception:
                server_ecdh_pub_b64 = ""
                session_key = auth_key
        else:
            session_key = auth_key

        def _dispose(sid=session_id) -> None:
            with self._sessions_lock:
                self._sessions.pop(sid, None)

        session = ServerTunnelSession(
            session_id=session_id,
            broker=broker,
            secret_key=session_key,
            handler=self.handler,
            on_dispose=_dispose,
        )
        with self._sessions_lock:
            self._sessions[session_id] = session

        welcome = {
            "sessionId": session_id,
            "deviceName": self.device_name_provider(),
            "directUrls": self.direct_urls_provider(),
            "serverEcdhPubB64": server_ecdh_pub_b64,
            "tlsCertSha256": normalize_fingerprint(self.tls_cert_sha256_provider()),
        }
        enc_welcome = encrypt_aes_gcm(auth_key, json.dumps(welcome).encode("utf-8"))
        welcome_env = json.dumps(
            {
                "type": "welcome",
                "clientId": client_id,
                "payloadB64": base64.b64encode(enc_welcome).decode("ascii"),
            }
        ).encode("utf-8")
        broker.publish(reply_topic, welcome_env)

    def stop(self) -> None:
        self._stop_ev.set()
        with self._sessions_lock:
            sessions = list(self._sessions.values())
            self._sessions.clear()
        if sessions:
            for s in sessions:
                s.notify_shutdown("เซิร์ฟเวอร์ปิดการทำงานแล้ว")
            time.sleep(0.35)
        for s in sessions:
            try:
                s.close()
            except Exception:
                pass
        for b in self._brokers:
            try:
                b.close()
            except Exception:
                pass
        self._brokers = []
        self.on_status_changed(False, "ปิดระบบ Cloud ID")


# ---------------------------------------------------------------------------
# UDP LAN Discovery Beacon + Optional mDNS Advertiser
# ---------------------------------------------------------------------------

class LanDiscoveryBeacon:
    def __init__(self, on_log: Callable[[str], None] = lambda _m: None):
        self.on_log = on_log
        self._stop_ev = threading.Event()
        self._sock: Optional[socket.socket] = None

    def start(self, device_name: str, http_port: int, cloud_code: str, tls_cert_sha256: str) -> None:
        self.stop()
        self._stop_ev.clear()
        payload = json.dumps(
            {
                "app": "PocketCloud",
                "deviceName": device_name,
                "port": http_port,
                "cloudId": cloud_code,
                "tls": True,
                "tlsCertSha256": normalize_fingerprint(tls_cert_sha256),
            }
        ).encode("utf-8")

        threading.Thread(target=self._listen_loop, args=(payload,), daemon=True).start()
        threading.Thread(target=self._broadcast_loop, args=(payload,), daemon=True).start()

    def _listen_loop(self, payload: bytes) -> None:
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.bind(("0.0.0.0", DISCOVERY_UDP_PORT))
            sock.settimeout(1.0)
            self._sock = sock
            self.on_log(f"เปิดระบบค้นหา UDP LAN (พอร์ต {DISCOVERY_UDP_PORT})")
            while not self._stop_ev.is_set():
                try:
                    data, addr = sock.recvfrom(1024)
                    if data.decode("utf-8", errors="ignore").strip() == DISCOVERY_PROBE_TEXT:
                        sock.sendto(payload, addr)
                except socket.timeout:
                    continue
                except OSError:
                    break
        except Exception as exc:
            self.on_log(f"UDP Beacon ไม่พร้อมใช้งาน ({exc})")

    def _broadcast_loop(self, payload: bytes) -> None:
        while not self._stop_ev.is_set():
            ips = get_local_ipv4_addresses()
            targets = {"255.255.255.255"}
            for ip in ips:
                if "." in ip:
                    targets.add(ip.rsplit(".", 1)[0] + ".255")
            try:
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                    for t in targets:
                        try:
                            s.sendto(payload, (t, DISCOVERY_UDP_PORT))
                        except OSError:
                            pass
            except OSError:
                pass
            if self._stop_ev.wait(2.5):
                break

    def stop(self) -> None:
        self._stop_ev.set()
        sock = self._sock
        self._sock = None
        if sock is not None:
            try:
                sock.close()
            except Exception:
                pass


class MdnsAdvertiser:
    def __init__(self, on_log: Callable[[str], None] = lambda _m: None):
        self.on_log = on_log
        self._zc = None
        self._info = None

    def start(self, device_name: str, port: int, cloud_code: str, tls_cert_sha256: str) -> None:
        self.stop()
        try:
            from zeroconf import ServiceInfo, Zeroconf

            ips = get_local_ipv4_addresses()
            addrs = [socket.inet_aton(ip) for ip in ips] or [socket.inet_aton("127.0.0.1")]
            safe_name = "".join(ch if ch.isalnum() or ch in ("-", "_", " ") else "_" for ch in device_name).strip() or "PocketCloudPC"
            info = ServiceInfo(
                type_=NSD_SERVICE_TYPE,
                name=f"PocketCloud-{safe_name}.{NSD_SERVICE_TYPE}",
                addresses=addrs,
                port=port,
                properties={
                    "cid": normalize_cloud_code(cloud_code),
                    "fp": normalize_fingerprint(tls_cert_sha256),
                    "tls": "1",
                },
            )
            zc = Zeroconf()
            zc.register_service(info)
            self._zc = zc
            self._info = info
            self.on_log(f"ลงทะเบียน mDNS/NSD ({NSD_SERVICE_TYPE}) แล้ว")
        except Exception:
            pass

    def stop(self) -> None:
        zc = self._zc
        info = self._info
        self._zc = None
        self._info = None
        if zc is not None:
            try:
                if info is not None:
                    zc.unregister_service(info)
                zc.close()
            except Exception:
                pass


# ---------------------------------------------------------------------------
# Optional Custom Relay WebSocket Tunnel (compatible with relay-server/server.js)
# ---------------------------------------------------------------------------

class RelayTunnelClient:
    def __init__(
        self,
        relay_base_url: str,
        room_id: str,
        handler: CloudRequestHandler,
        on_status_changed: Callable[[str, str], None] = lambda _st, _msg: None,
    ):
        self.relay_base_url = relay_base_url.strip().rstrip("/")
        self.room_id = room_id.strip()
        self.handler = handler
        self.on_status_changed = on_status_changed
        self._stop_ev = threading.Event()
        self._ws: Optional[websocket.WebSocket] = None
        self._send_lock = threading.Lock()
        self._streams_lock = threading.Lock()
        self._streams: Dict[str, _QueueBodyStream] = {}
        self._cancelled: Dict[str, threading.Event] = {}

    def public_client_url(self) -> str:
        raw = self.relay_base_url
        low = raw.lower()
        if low.startswith("wss://"):
            http_base = "https://" + raw[6:]
        elif low.startswith("ws://"):
            http_base = "http://" + raw[5:]
        elif low.startswith(("http://", "https://")):
            http_base = raw
        else:
            http_base = "https://" + raw
        return f"{http_base}/r/{url_encode(self.room_id)}"

    def _host_ws_url(self) -> str:
        raw = self.relay_base_url
        low = raw.lower()
        if low.startswith("https://"):
            ws_base = "wss://" + raw[8:]
        elif low.startswith("http://"):
            ws_base = "ws://" + raw[7:]
        elif low.startswith(("ws://", "wss://")):
            ws_base = raw
        else:
            ws_base = "wss://" + raw
        return f"{ws_base}/host/{url_encode(self.room_id)}"

    def start(self) -> None:
        self._stop_ev.clear()
        threading.Thread(target=self._loop, daemon=True).start()

    def _loop(self) -> None:
        while not self._stop_ev.is_set():
            try:
                ws_url = self._host_ws_url()
                self.on_status_changed("CONNECTING", "กำลังเชื่อมต่อ Relay...")
                ws = websocket.create_connection(ws_url, timeout=8.0)
                ws.settimeout(2.0)
                self._ws = ws
                self.on_status_changed("CONNECTED", f"เชื่อมต่อ Relay แล้ว ({self.public_client_url()})")
                while not self._stop_ev.is_set():
                    try:
                        opcode, data = ws.recv_data()
                        if opcode == websocket.ABNF.OPCODE_CLOSE:
                            break
                        if opcode == websocket.ABNF.OPCODE_TEXT:
                            text = data.decode("utf-8", errors="replace") if isinstance(data, bytes) else data
                            self._handle_control(text)
                        elif opcode == websocket.ABNF.OPCODE_BINARY and data:
                            self._handle_binary(data)
                    except websocket.WebSocketTimeoutException:
                        continue
            except Exception as exc:
                if not self._stop_ev.is_set():
                    self.on_status_changed("ERROR", f"Relay ขัดข้อง: {exc}")
            finally:
                self._abort_all("Relay disconnected")
                if self._ws is not None:
                    try:
                        self._ws.close()
                    except Exception:
                        pass
                    self._ws = None
            if self._stop_ev.wait(4.0):
                break
        self.on_status_changed("DISCONNECTED", "ปิดการเชื่อมต่อ Relay")

    def _send_text(self, obj: dict) -> None:
        ws = self._ws
        if ws is None:
            return
        with self._send_lock:
            ws.send(json.dumps(obj))

    def _send_binary(self, payload: bytes) -> None:
        ws = self._ws
        if ws is None:
            return
        with self._send_lock:
            ws.send_binary(payload)

    def _handle_binary(self, data: bytes) -> None:
        if len(data) < 3 or data[0] != FRAME_REQ_CHUNK:
            return
        id_len = data[1]
        if len(data) < 2 + id_len:
            return
        req_id = data[2 : 2 + id_len].decode("utf-8", errors="ignore")
        with self._streams_lock:
            st = self._streams.get(req_id)
        if st is not None and len(data) > 2 + id_len:
            st.push(data[2 + id_len :])

    def _handle_control(self, text: str) -> None:
        try:
            msg = json.loads(text)
        except Exception:
            return
        mtype = msg.get("type")
        req_id = msg.get("id", "")
        if mtype == "req_start":
            st = _QueueBodyStream()
            cancel_ev = threading.Event()
            with self._streams_lock:
                self._streams[req_id] = st
                self._cancelled[req_id] = cancel_ev
            threading.Thread(target=self._run_req, args=(msg, st, cancel_ev), daemon=True).start()
        elif mtype == "req_end":
            with self._streams_lock:
                st = self._streams.get(req_id)
            if st is not None:
                st.finish()
        elif mtype == "req_cancel":
            with self._streams_lock:
                ev = self._cancelled.get(req_id)
                st = self._streams.pop(req_id, None)
            if ev is not None:
                ev.set()
            if st is not None:
                st.abort(IOError("Cancelled"))

    def _run_req(self, msg: dict, st: _QueueBodyStream, cancel_ev: threading.Event) -> None:
        req_id = msg.get("id", "")
        try:
            raw_hdrs = msg.get("headers") or {}
            lower_hdrs = {str(k).lower(): str(v) for k, v in raw_hdrs.items()}
            try:
                clen = int(lower_hdrs.get("content-length", "-1") or "-1")
            except ValueError:
                clen = -1
            http_req = CloudHttpRequest(
                method=str(msg.get("method", "GET")),
                path=str(msg.get("path", "/")),
                query=str(msg.get("query", "")),
                headers=lower_hdrs,
                content_length=clen,
                body_reader=st.read,
                remote_address="relay",
            )
            resp = self.handler.handle(http_req)
            try:
                out_hdrs = dict(resp.headers)
                if resp.content_length >= 0:
                    out_hdrs["Content-Length"] = str(resp.content_length)
                self._send_text({"type": "res_start", "id": req_id, "status": resp.status, "headers": out_hdrs})
                if http_req.method.upper() != "HEAD":
                    id_bytes = req_id.encode("utf-8")
                    if resp.body_bytes is not None:
                        data = resp.body_bytes
                        off = 0
                        while off < len(data) and not cancel_ev.is_set():
                            chunk = data[off : off + 64 * 1024]
                            off += len(chunk)
                            self._send_binary(bytes([FRAME_RES_CHUNK, len(id_bytes)]) + id_bytes + chunk)
                    elif resp.body_stream is not None:
                        rem = resp.bytes_to_send
                        while rem > 0 and not cancel_ev.is_set():
                            chunk = resp.body_stream.read(min(64 * 1024, rem))
                            if not chunk:
                                break
                            rem -= len(chunk)
                            self._send_binary(bytes([FRAME_RES_CHUNK, len(id_bytes)]) + id_bytes + chunk)
                            self.handler.on_bytes_transferred(len(chunk))
                if not cancel_ev.is_set():
                    self._send_text({"type": "res_end", "id": req_id})
            finally:
                resp.close()
        except Exception as exc:
            try:
                self._send_text({"type": "res_error", "id": req_id, "message": str(exc)})
            except Exception:
                pass
        finally:
            with self._streams_lock:
                s = self._streams.pop(req_id, None)
                self._cancelled.pop(req_id, None)
            if s is not None:
                s.finish()

    def _abort_all(self, reason: str) -> None:
        with self._streams_lock:
            for ev in self._cancelled.values():
                ev.set()
            for st in self._streams.values():
                st.abort(IOError(reason))
            self._streams.clear()
            self._cancelled.clear()

    def stop(self) -> None:
        self._stop_ev.set()
        if self._ws is not None:
            try:
                self._ws.close()
            except Exception:
                pass


# ---------------------------------------------------------------------------
# High-Level Server Controller (manages lifecycle, stats, logs & diagnostics)
# ---------------------------------------------------------------------------

@dataclass
class ServerRuntimeState:
    is_running: bool = False
    actual_port: int = DEFAULT_PORT
    local_urls: List[str] = field(default_factory=list)
    tls_cert_sha256: str = ""
    cloud_online: bool = False
    cloud_status: str = "รอเปิดเซิร์ฟเวอร์"
    relay_status: str = "DISCONNECTED"
    relay_message: str = ""
    public_relay_url: str = ""
    diagnostic_ok: Optional[bool] = None
    diagnostic_text: str = ""
    active_connections: int = 0
    bytes_transferred: int = 0
    error_message: Optional[str] = None


class PocketCloudServerController:
    def __init__(
        self,
        config: ServerConfig,
        data_dir: Optional[str] = None,
        on_state_change: Optional[Callable[[ServerRuntimeState], None]] = None,
        on_log: Optional[Callable[[str], None]] = None,
    ):
        self.config = config
        self.data_dir = data_dir
        self._on_state_change = on_state_change
        self._on_log_cb = on_log

        self._lock = threading.Lock()
        self.state = ServerRuntimeState()
        self.tls_identity: TlsIdentity = ensure_tls_identity(data_dir, config.device_name)
        self.state.tls_cert_sha256 = self.tls_identity.sha256_fingerprint
        self._started_at_ms = int(time.time() * 1000)

        self._storage: Optional[LocalDiskCloudStorage] = None
        self._handler: Optional[CloudRequestHandler] = None
        self._https_server: Optional[EmbeddedHttpsServer] = None
        self._beacon: Optional[LanDiscoveryBeacon] = None
        self._mdns: Optional[MdnsAdvertiser] = None
        self._signaling: Optional[CloudSignalingServer] = None
        self._relay: Optional[RelayTunnelClient] = None
        self._net_watch_stop = threading.Event()

    def _emit_state(self) -> None:
        if self._on_state_change:
            try:
                self._on_state_change(self.state)
            except Exception:
                pass

    def log(self, msg: str) -> None:
        stamp = time.strftime("%H:%M:%S")
        line = f"[{stamp}] {msg}"
        if self._on_log_cb:
            try:
                self._on_log_cb(line)
            except Exception:
                pass

    def _add_bytes(self, n: int) -> None:
        if n <= 0:
            return
        with self._lock:
            self.state.bytes_transferred += n
        self._emit_state()

    def _set_active_conns(self, count: int) -> None:
        with self._lock:
            self.state.active_connections = count
        self._emit_state()

    def refresh_network_urls(self) -> List[str]:
        port = self.state.actual_port or self.config.port
        ips = get_local_ipv4_addresses()
        urls = [f"https://{ip}:{port}" for ip in ips]
        self.state.local_urls = urls
        self._emit_state()
        return urls

    def build_current_connection_link(self) -> str:
        if self.state.relay_status == "CONNECTED" and self.state.public_relay_url:
            primary_url = self.state.public_relay_url
        elif self.state.local_urls:
            primary_url = self.state.local_urls[0]
        else:
            primary_url = f"cloud://{self.config.cloud_code}"
        return build_connection_link(
            url=primary_url,
            pin=self.config.access_pin,
            name=self.config.device_name,
            cloud_id=self.config.cloud_code,
            tls_cert_sha256=self.tls_identity.sha256_fingerprint,
        )

    def start(self) -> None:
        if self.state.is_running:
            return
        folder = (self.config.folder_path or "").strip()
        if not folder or not os.path.isdir(folder):
            self.state.error_message = "กรุณาเลือกโฟลเดอร์ที่จะแชร์ก่อนเปิดเซิร์ฟเวอร์"
            self._emit_state()
            raise ValueError(self.state.error_message)

        self.state.error_message = None
        self._started_at_ms = int(time.time() * 1000)
        self._storage = LocalDiskCloudStorage(folder)
        self.tls_identity = ensure_tls_identity(self.data_dir, self.config.device_name)
        self.state.tls_cert_sha256 = self.tls_identity.sha256_fingerprint

        self._handler = CloudRequestHandler(
            storage_provider=lambda: self._storage,
            config_provider=lambda: self.config,
            tls_cert_sha256_provider=lambda: self.tls_identity.sha256_fingerprint,
            started_at_provider=lambda: self._started_at_ms,
            on_log=self.log,
            on_bytes_transferred=self._add_bytes,
        )

        ssl_ctx = create_server_ssl_context(self.tls_identity)
        self._https_server = EmbeddedHttpsServer(
            port=self.config.port,
            handler=self._handler,
            ssl_context=ssl_ctx,
            on_active_connections=self._set_active_conns,
            on_bytes_transferred=self._add_bytes,
        )
        actual_port = self._https_server.start()
        self.state.actual_port = actual_port
        self.state.is_running = True
        self.refresh_network_urls()

        self.log(f"เปิด HTTPS (TLS) เซิร์ฟเวอร์บนพอร์ต {actual_port} สำเร็จ • แชร์: {folder}")
        if actual_port != self.config.port:
            self.log(f"พอร์ต {self.config.port} ถูกใช้งานอยู่ จึงสลับไปใช้พอร์ต {actual_port} อัตโนมัติ")

        self._beacon = LanDiscoveryBeacon(on_log=self.log)
        self._beacon.start(
            self.config.device_name,
            actual_port,
            self.config.cloud_code,
            self.tls_identity.sha256_fingerprint,
        )

        self._mdns = MdnsAdvertiser(on_log=self.log)
        self._mdns.start(
            self.config.device_name,
            actual_port,
            self.config.cloud_code,
            self.tls_identity.sha256_fingerprint,
        )

        def _on_cloud_status(online: bool, msg: str) -> None:
            self.state.cloud_online = online
            self.state.cloud_status = msg
            self.log(f"Cloud ID: {msg}")
            self._emit_state()

        self._signaling = CloudSignalingServer(
            cloud_code_provider=lambda: self.config.cloud_code,
            pin_provider=lambda: self.config.access_pin,
            device_name_provider=lambda: self.config.device_name,
            direct_urls_provider=lambda: list(self.state.local_urls),
            handler=self._handler,
            tls_cert_sha256_provider=lambda: self.tls_identity.sha256_fingerprint,
            on_status_changed=_on_cloud_status,
        )
        self._signaling.start()

        if self.config.relay_enabled and self.config.relay_url.strip():
            def _on_relay_status(st: str, msg: str) -> None:
                self.state.relay_status = st
                self.state.relay_message = msg
                if self._relay is not None:
                    self.state.public_relay_url = self._relay.public_client_url()
                self.log(f"Relay: {msg}")
                self._emit_state()

            self._relay = RelayTunnelClient(
                relay_base_url=self.config.relay_url,
                room_id=self.config.relay_room_id,
                handler=self._handler,
                on_status_changed=_on_relay_status,
            )
            self._relay.start()

        self._net_watch_stop.clear()
        threading.Thread(target=self._self_diag_and_watch, args=(actual_port,), daemon=True).start()
        self._emit_state()

    def _self_diag_and_watch(self, actual_port: int) -> None:
        self.state.diagnostic_ok = None
        self.state.diagnostic_text = "กำลังทดสอบความพร้อมของเซิร์ฟเวอร์ (HTTPS/TLS)..."
        self._emit_state()

        loopback_ok = False
        try:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            if hasattr(ssl, "TLSVersion"):
                ctx.minimum_version = ssl.TLSVersion.TLSv1_2
            with socket.create_connection(("127.0.0.1", actual_port), timeout=2.5) as raw:
                with ctx.wrap_socket(raw, server_hostname="127.0.0.1") as tls_sock:
                    der = tls_sock.getpeercert(binary_form=True)
                    fp_ok = bool(der and hashlib.sha256(der).hexdigest().lower() == self.tls_identity.sha256_fingerprint)
                    tls_sock.sendall(b"GET /api/ping HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
                    data = b""
                    while True:
                        chunk = tls_sock.recv(4096)
                        if not chunk:
                            break
                        data += chunk
                    loopback_ok = fp_ok and b"200 OK" in data and b'"PocketCloud"' in data
        except Exception:
            loopback_ok = False

        item_count = None
        if self._storage is not None:
            items = self._storage.list_files("")
            item_count = len(items) if items is not None else None

        if loopback_ok and item_count is not None:
            msg = f"ตรวจสอบตัวเองผ่าน: HTTPS (TLS) พอร์ต {actual_port} พร้อม • พบไฟล์/โฟลเดอร์ {item_count} รายการ"
            self.state.diagnostic_ok = True
            self.state.diagnostic_text = msg
            self.log(msg)
        else:
            msg = f"ตรวจพบปัญหาภายใน: loopbackTLS={loopback_ok}, อ่านโฟลเดอร์={item_count is not None}"
            self.state.diagnostic_ok = False
            self.state.diagnostic_text = msg
            self.log(msg)
        self._emit_state()

        prev_ips = get_local_ipv4_addresses()
        while not self._net_watch_stop.wait(5.0):
            if not self.state.is_running:
                break
            cur_ips = get_local_ipv4_addresses()
            if cur_ips != prev_ips:
                prev_ips = cur_ips
                self.refresh_network_urls()

    def stop(self) -> None:
        self._net_watch_stop.set()
        if self._handler is not None:
            try:
                notified = self._handler.notify_shutdown("เซิร์ฟเวอร์ปิดการทำงานแล้ว")
                if notified > 0:
                    self.log(f"ส่งสัญญาณแจ้ง Client ({notified} เครื่อง) ตัดการเชื่อมต่ออัตโนมัติ")
                    time.sleep(0.15)
            except Exception:
                pass
        for comp in (self._signaling, self._relay, self._beacon, self._mdns, self._https_server):
            if comp is not None:
                try:
                    comp.stop()
                except Exception:
                    pass
        self._relay = None
        self._signaling = None
        self._beacon = None
        self._mdns = None
        self._https_server = None
        self._handler = None
        was_running = self.state.is_running
        self.state.is_running = False
        self.state.cloud_online = False
        self.state.cloud_status = "ปิดระบบ Cloud ID"
        self.state.relay_status = "DISCONNECTED"
        self.state.active_connections = 0
        self.state.diagnostic_ok = None
        self.state.diagnostic_text = ""
        if was_running:
            self.log("ปิดเซิร์ฟเวอร์แล้ว")
        self._emit_state()
