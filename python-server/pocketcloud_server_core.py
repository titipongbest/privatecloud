"""
PocketCloud PC Server Core:
- Persistent ECDSA P-256 TLS 1.3/1.2 self-signed X.509 v3 identity + SHA-256 pinning
- Crypto engine (byte-for-byte compatible with Android PocketCloud v1.5.x:
  PBKDF2-HMAC-SHA256 120k, Ephemeral ECDH P-256 + HKDF-SHA256 PFS, AES-256-GCM + AAD)
- LocalDiskCloudStorage (strict path traversal guard, 30s sorted dir cache, Pillow image & ffmpeg video thumbnails)
- CloudRequestHandler (100% API parity with Android CloudRequestHandler.kt:
  /api/ping, /api/info, /api/files + GZIP + pagination + search, /api/download + HEAD + Range 206 + suffix,
  /api/thumbnail, /api/mkdir, /api/upload streaming/chunked, /api/rename, DELETE /api/file,
  brute-force HTTP 429 lockout, constant-time PIN verification, security headers)
- Multi-threaded EmbeddedHttpsServer with automatic port fallback
"""
from __future__ import annotations

import base64
from collections import OrderedDict
import datetime
import gzip
import hashlib
import hmac
import io
import ipaddress
import json
import mimetypes
import os
import platform
import queue
import secrets
import shutil
import socket
import socketserver
import ssl
import stat
import struct
import subprocess
import threading
import time
import urllib.parse
from dataclasses import asdict, dataclass, field
from typing import BinaryIO, Callable, Dict, Iterator, List, Optional, Tuple

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.x509.oid import NameOID
from PIL import Image, ImageOps

APP_VERSION = "1.6.6"
APP_CREDIT = "By NorthXbar"
PROTOCOL_VERSION = "1.6"
HEADER_TOKEN = "X-Cloud-Token"
DEFAULT_PORT = 8080
DISCOVERY_UDP_PORT = 45678
DISCOVERY_PROBE_TEXT = "POCKETCLOUD_DISCOVER_V1"
NSD_SERVICE_TYPE = "_pocketcloud._tcp.local."

FRAME_REQ_CHUNK = 0x01
FRAME_RES_CHUNK = 0x02

CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".heic", ".heif", ".tif", ".tiff"}
VIDEO_EXTS = {".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".3gp", ".ts", ".flv", ".wmv"}
AUDIO_EXTS = {".mp3", ".m4a", ".aac", ".wav", ".ogg", ".flac", ".opus", ".wma"}


# ---------------------------------------------------------------------------
# App Data Directory & Persistent Config
# ---------------------------------------------------------------------------

def get_app_data_dir() -> str:
    if os.name == "nt":
        base = os.environ.get("APPDATA") or os.path.expanduser("~")
        path = os.path.join(base, "PocketCloudServer")
    else:
        base = os.environ.get("XDG_CONFIG_HOME") or os.path.join(os.path.expanduser("~"), ".config")
        path = os.path.join(base, "pocketcloud-server")
    os.makedirs(path, exist_ok=True)
    return path


def generate_cloud_code(length: int = 6) -> str:
    return "".join(secrets.choice(CODE_ALPHABET) for _ in range(length))


def generate_strong_pin(digits: int = 8) -> str:
    n = max(6, min(16, digits))
    first = str(1 + secrets.randbelow(9))
    rest = "".join(str(secrets.randbelow(10)) for _ in range(n - 1))
    return first + rest


def generate_room_id() -> str:
    chars = "abcdefghijklmnopqrstuvwxyz0123456789"
    return "pc-" + "".join(secrets.choice(chars) for _ in range(10))


def default_device_name() -> str:
    host = (platform.node() or socket.gethostname() or "My PC").strip()
    return host[:40] if host else "My PC"


@dataclass
class ServerConfig:
    device_name: str = field(default_factory=default_device_name)
    folder_path: str = ""
    port: int = DEFAULT_PORT
    access_pin: str = field(default_factory=lambda: generate_strong_pin(8))
    cloud_code: str = field(default_factory=lambda: generate_cloud_code(6))
    allow_write: bool = True
    relay_enabled: bool = False
    relay_url: str = ""
    relay_room_id: str = field(default_factory=generate_room_id)


def load_config(data_dir: Optional[str] = None) -> ServerConfig:
    cfg_dir = data_dir or get_app_data_dir()
    cfg_path = os.path.join(cfg_dir, "config.json")
    cfg = ServerConfig()
    if os.path.isfile(cfg_path):
        try:
            with open(cfg_path, "r", encoding="utf-8") as f:
                raw = json.load(f)
            if isinstance(raw, dict):
                cfg.device_name = str(raw.get("device_name") or cfg.device_name).strip() or default_device_name()
                cfg.folder_path = str(raw.get("folder_path") or "").strip()
                port = int(raw.get("port") or DEFAULT_PORT)
                cfg.port = port if 1024 <= port <= 65535 else DEFAULT_PORT
                pin = str(raw.get("access_pin", cfg.access_pin)).strip()
                cfg.access_pin = pin
                code = normalize_cloud_code(str(raw.get("cloud_code") or ""))
                cfg.cloud_code = code if len(code) >= 5 else generate_cloud_code(6)
                cfg.allow_write = bool(raw.get("allow_write", True))
                cfg.relay_enabled = bool(raw.get("relay_enabled", False))
                cfg.relay_url = str(raw.get("relay_url") or "").strip()
                rid = str(raw.get("relay_room_id") or "").strip()
                cfg.relay_room_id = rid or generate_room_id()
        except Exception:
            pass
    save_config(cfg, cfg_dir)
    return cfg


def save_config(cfg: ServerConfig, data_dir: Optional[str] = None) -> None:
    cfg_dir = data_dir or get_app_data_dir()
    os.makedirs(cfg_dir, exist_ok=True)
    cfg_path = os.path.join(cfg_dir, "config.json")
    tmp_path = cfg_path + ".tmp"
    try:
        with open(tmp_path, "w", encoding="utf-8") as f:
            json.dump(asdict(cfg), f, ensure_ascii=False, indent=2)
        os.replace(tmp_path, cfg_path)
    except Exception:
        try:
            if os.path.exists(tmp_path):
                os.remove(tmp_path)
        except OSError:
            pass


# ---------------------------------------------------------------------------
# Protocol / Formatting / Crypto Helpers (identical to Android shared module)
# ---------------------------------------------------------------------------

def url_encode(value: str) -> str:
    return urllib.parse.quote(value, safe="")


def url_decode(value: str) -> str:
    return urllib.parse.unquote(value)


def normalize_cloud_code(raw: str) -> str:
    cleaned = (raw or "").strip()
    if cleaned.lower().startswith("cloud://"):
        cleaned = cleaned[8:]
    return cleaned.replace("-", "").replace(" ", "").upper()


def format_cloud_code_display(code: str) -> str:
    clean = normalize_cloud_code(code)
    if len(clean) == 6:
        return f"{clean[:3]}-{clean[3:]}"
    return clean


def normalize_fingerprint(raw: str) -> str:
    return "".join(ch for ch in (raw or "").strip().lower() if ch in "0123456789abcdef")


def format_short_fingerprint(sha256_hex: str) -> str:
    clean = normalize_fingerprint(sha256_hex).upper()
    if len(clean) < 16:
        return clean
    return f"{clean[0:4]}:{clean[4:8]}:{clean[8:12]}:{clean[12:16]}"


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


def parse_query_params(query: str) -> Dict[str, str]:
    params: Dict[str, str] = {}
    if not query:
        return params
    for pair in query.split("&"):
        if not pair:
            continue
        if "=" in pair:
            k, v = pair.split("=", 1)
            params[url_decode(k)] = url_decode(v)
        else:
            params[url_decode(pair)] = ""
    return params


def normalize_safe_path(raw: Optional[str]) -> Optional[str]:
    if raw is None or not raw.strip():
        return ""
    replaced = raw.replace("\\", "/").strip("/")
    if not replaced:
        return ""
    parts: List[str] = []
    for seg in replaced.split("/"):
        if not seg or seg == ".":
            continue
        if seg == ".." or "\x00" in seg:
            return None
        parts.append(seg)
    return "/".join(parts)


def is_safe_single_name(name: Optional[str]) -> bool:
    if not name or not name.strip():
        return False
    clean = name.strip()
    if clean in (".", ".."):
        return False
    if any(ch in clean for ch in ("/", "\\", "\x00")):
        return False
    return True


def guess_mime_type(file_name: str) -> str:
    ext = os.path.splitext(file_name)[1].lower()
    overrides = {
        ".webp": "image/webp",
        ".heic": "image/heic",
        ".heif": "image/heif",
        ".mkv": "video/x-matroska",
        ".mp4": "video/mp4",
        ".m4v": "video/mp4",
        ".webm": "video/webm",
        ".mov": "video/quicktime",
        ".3gp": "video/3gpp",
        ".ts": "video/mp2t",
        ".mp3": "audio/mpeg",
        ".m4a": "audio/mp4",
        ".flac": "audio/flac",
        ".ogg": "audio/ogg",
        ".opus": "audio/opus",
        ".wav": "audio/wav",
        ".json": "application/json",
        ".md": "text/markdown",
        ".log": "text/plain",
        ".kt": "text/plain",
        ".py": "text/plain",
    }
    if ext in overrides:
        return overrides[ext]
    mime, _ = mimetypes.guess_type(file_name)
    return mime or "application/octet-stream"


def build_connection_link(
    url: str,
    pin: str,
    name: str,
    cloud_id: str = "",
    tls_cert_sha256: str = "",
) -> str:
    clean_url = (url or "").strip().rstrip("/")
    base = (
        f"pocketcloud://connect?url={url_encode(clean_url)}"
        f"&pin={url_encode(pin or '')}"
        f"&name={url_encode(name or 'PocketCloud')}"
    )
    clean_cid = normalize_cloud_code(cloud_id)
    if clean_cid:
        base += f"&cid={url_encode(clean_cid)}"
    clean_fp = normalize_fingerprint(tls_cert_sha256)
    if clean_fp:
        base += f"&fp={url_encode(clean_fp)}"
    return base


def sha256_hex(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def room_topic_hash(cloud_code: str) -> str:
    clean = normalize_cloud_code(cloud_code)
    return sha256_hex(f"pocketcloud-room-v1:{clean}")[:32]


def wan_topic_hash(public_ipv4: str) -> str:
    return sha256_hex(f"pocketcloud-wan-v1:{public_ipv4.strip()}")[:24]


def constant_time_equals(a: Optional[str], b: Optional[str]) -> bool:
    if a is None or b is None:
        return False
    return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))


def derive_aes_key(cloud_code: str, pin: str) -> bytes:
    clean = normalize_cloud_code(cloud_code)
    salt = f"pocketcloud-e2ee-v2:{clean}".encode("utf-8")
    effective_pass = (pin.strip() or "NOPIN").encode("utf-8")
    return hashlib.pbkdf2_hmac("sha256", effective_pass, salt, 120_000, dklen=32)


def generate_ecdh_keypair() -> Tuple[ec.EllipticCurvePrivateKey, bytes]:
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
# Persistent ECDSA P-256 Self-Signed X.509 v3 TLS Identity
# ---------------------------------------------------------------------------

@dataclass
class TlsIdentity:
    cert_path: str
    key_path: str
    cert_der: bytes
    sha256_fingerprint: str


def ensure_tls_identity(
    data_dir: Optional[str] = None,
    common_name: str = "PocketCloud Server",
) -> TlsIdentity:
    cfg_dir = data_dir or get_app_data_dir()
    os.makedirs(cfg_dir, exist_ok=True)
    cert_path = os.path.join(cfg_dir, "tls_cert.pem")
    key_path = os.path.join(cfg_dir, "tls_key.pem")

    if os.path.isfile(cert_path) and os.path.isfile(key_path):
        try:
            with open(cert_path, "rb") as f:
                cert = x509.load_pem_x509_certificate(f.read())
            with open(key_path, "rb") as f:
                serialization.load_pem_private_key(f.read(), password=None)
            now = datetime.datetime.now(datetime.timezone.utc)
            not_after = getattr(cert, "not_valid_after_utc", cert.not_valid_after.replace(tzinfo=datetime.timezone.utc))
            if not_after > now + datetime.timedelta(days=30):
                cert_der = cert.public_bytes(serialization.Encoding.DER)
                fp = hashlib.sha256(cert_der).hexdigest().lower()
                return TlsIdentity(cert_path=cert_path, key_path=key_path, cert_der=cert_der, sha256_fingerprint=fp)
        except Exception:
            pass

    priv_key = ec.generate_private_key(ec.SECP256R1())
    subject = issuer = x509.Name(
        [
            x509.NameAttribute(NameOID.COMMON_NAME, (common_name or "PocketCloud Server")[:60]),
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "PocketCloud"),
        ]
    )
    now = datetime.datetime.now(datetime.timezone.utc)
    san_entries: List[x509.GeneralName] = [
        x509.DNSName("pocketcloud.local"),
        x509.DNSName("localhost"),
        x509.IPAddress(ipaddress.IPv4Address("127.0.0.1")),
    ]
    for ip_str in get_local_ipv4_addresses():
        try:
            san_entries.append(x509.IPAddress(ipaddress.IPv4Address(ip_str)))
        except ValueError:
            pass

    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(priv_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
        .sign(priv_key, hashes.SHA256())
    )
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = priv_key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    with open(cert_path, "wb") as f:
        f.write(cert_pem)
    with open(key_path, "wb") as f:
        f.write(key_pem)
    try:
        os.chmod(key_path, 0o600)
    except OSError:
        pass

    cert_der = cert.public_bytes(serialization.Encoding.DER)
    fp = hashlib.sha256(cert_der).hexdigest().lower()
    return TlsIdentity(cert_path=cert_path, key_path=key_path, cert_der=cert_der, sha256_fingerprint=fp)


def create_server_ssl_context(identity: TlsIdentity) -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    if hasattr(ssl, "TLSVersion"):
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=identity.cert_path, keyfile=identity.key_path)
    return ctx


# ---------------------------------------------------------------------------
# Network Helpers (LAN IPs & Public IPv4 via STUN/HTTPS)
# ---------------------------------------------------------------------------

def get_local_ipv4_addresses() -> List[str]:
    ips: List[str] = []
    seen = set()

    def _add(ip: str) -> None:
        if not ip or ip in seen or ip.startswith("127.") or ip.startswith("169.254."):
            return
        try:
            addr = ipaddress.IPv4Address(ip)
            if addr.is_private:
                seen.add(ip)
                ips.append(ip)
        except ValueError:
            pass

    # Primary outbound interface IP first
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            _add(s.getsockname()[0])
    except Exception:
        pass

    # All hostname-bound IPv4 interfaces
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            _add(info[4][0])
    except Exception:
        pass

    # Prefer 192.168 / 10 / 172 LAN over virtual adapters if possible
    return ips


def resolve_public_ipv4(timeout: float = 2.0) -> Optional[str]:
    for host, port in (("stun.l.google.com", 19302), ("stun.cloudflare.com", 3478)):
        try:
            ip = _query_stun_ipv4(host, port, timeout)
            if ip:
                return ip
        except Exception:
            pass
    try:
        import requests
        for url in ("https://api.ipify.org", "https://checkip.amazonaws.com"):
            try:
                resp = requests.get(url, timeout=timeout)
                if resp.status_code == 200:
                    cand = resp.text.strip()
                    ipaddress.IPv4Address(cand)
                    return cand
            except Exception:
                pass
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
# Local Disk Storage Engine (with path traversal guard & thumbnail cache)
# ---------------------------------------------------------------------------

class LocalDiskCloudStorage:
    def __init__(self, root_dir: str):
        self.root_dir = os.path.realpath(root_dir)
        self._thumb_lock = threading.Lock()
        self._thumb_cache: "OrderedDict[Tuple[str, int, int], bytes]" = OrderedDict()
        self._max_thumb_cache = 256

    def get_root_name(self) -> str:
        name = os.path.basename(self.root_dir.rstrip("/\\"))
        return name or self.root_dir

    def resolve_path(self, relative_path: str) -> Optional[str]:
        if not relative_path:
            return self.root_dir
        clean = normalize_safe_path(relative_path)
        if clean is None:
            return None
        parts = clean.split("/") if clean else []
        candidate = os.path.realpath(os.path.join(self.root_dir, *parts))
        try:
            if os.path.commonpath([self.root_dir, candidate]) != self.root_dir:
                return None
        except ValueError:
            return None
        return candidate

    @staticmethod
    def _to_item(full_path: str, rel_path: str, name: str, st: os.stat_result, is_dir: bool) -> dict:
        return {
            "name": name,
            "path": rel_path,
            "isDirectory": is_dir,
            "size": 0 if is_dir else int(st.st_size),
            "lastModified": int(st.st_mtime * 1000),
            "mimeType": "inode/directory" if is_dir else guess_mime_type(name),
        }

    def list_files(self, relative_path: str) -> Optional[List[dict]]:
        target = self.resolve_path(relative_path)
        if target is None or not os.path.isdir(target):
            return None
        items: List[dict] = []
        try:
            with os.scandir(target) as it:
                for entry in it:
                    if ".pctmp_" in entry.name:
                        continue
                    try:
                        st = entry.stat(follow_symlinks=True)
                        is_dir = entry.is_dir(follow_symlinks=True)
                        rel = f"{relative_path}/{entry.name}" if relative_path else entry.name
                        items.append(self._to_item(entry.path, rel, entry.name, st, is_dir))
                    except OSError:
                        continue
        except OSError:
            return None
        return items

    def get_item(self, relative_path: str) -> Optional[dict]:
        target = self.resolve_path(relative_path)
        if target is None or not os.path.exists(target):
            return None
        try:
            st = os.stat(target)
            is_dir = os.path.isdir(target)
            name = os.path.basename(target) if relative_path else self.get_root_name()
            return self._to_item(target, relative_path, name, st, is_dir)
        except OSError:
            return None

    def open_file(self, relative_path: str) -> Optional[Tuple[dict, BinaryIO]]:
        target = self.resolve_path(relative_path)
        if target is None or not os.path.isfile(target):
            return None
        try:
            st = os.stat(target)
            item = self._to_item(target, relative_path, os.path.basename(target), st, False)
            fh = open(target, "rb")
            return item, fh
        except OSError:
            return None

    def create_directory(self, parent_rel: str, name: str) -> Optional[dict]:
        parent = self.resolve_path(parent_rel)
        if parent is None or not os.path.isdir(parent):
            return None
        target = os.path.join(parent, name)
        resolved_target = os.path.realpath(target)
        try:
            if os.path.commonpath([self.root_dir, resolved_target]) != self.root_dir:
                return None
            os.makedirs(resolved_target, exist_ok=True)
            st = os.stat(resolved_target)
            rel = f"{parent_rel}/{name}" if parent_rel else name
            return self._to_item(resolved_target, rel, name, st, True)
        except (OSError, ValueError):
            return None

    @staticmethod
    def _clear_readonly(path: str) -> None:
        try:
            if os.path.exists(path):
                os.chmod(path, stat.S_IWRITE | stat.S_IREAD)
        except OSError:
            pass

    @classmethod
    def _safe_remove(cls, path: str) -> None:
        if not os.path.exists(path):
            return
        cls._clear_readonly(path)
        for delay in (0.0, 0.05, 0.15, 0.3):
            if delay > 0:
                time.sleep(delay)
            try:
                os.remove(path)
                return
            except FileNotFoundError:
                return
            except OSError:
                continue

        # Defender/antivirus may still hold the temp file briefly — retry cleanup in background
        def _delayed_cleanup(target: str) -> None:
            for d in (1.5, 3.0, 6.0):
                time.sleep(d)
                try:
                    if not os.path.exists(target):
                        return
                    cls._clear_readonly(target)
                    os.remove(target)
                    return
                except OSError:
                    continue

        threading.Thread(target=_delayed_cleanup, args=(path,), daemon=True).start()

    @classmethod
    def _safe_replace_file(cls, tmp_path: str, dest_path: str) -> None:
        """
        Windows-resilient atomic replace:
        1) Clears READONLY bit on destination (Windows MoveFileExW fails with WinError 5 on read-only targets).
        2) Retries os.replace() with short backoff to outlast Windows Defender scans and closing read handles.
        3) Falls back to in-place overwrite + truncate when WinError 5/32 still blocks rename-over-target
           (e.g. Explorer preview / shared handle / parent folder ACL without Delete permission).
        """
        if os.path.exists(dest_path):
            cls._clear_readonly(dest_path)

        last_err: Optional[OSError] = None
        for delay in (0.0, 0.05, 0.1, 0.15, 0.25, 0.35, 0.5, 0.7):
            if delay > 0:
                time.sleep(delay)
            try:
                os.replace(tmp_path, dest_path)
                return
            except PermissionError as exc:
                last_err = exc
                cls._clear_readonly(dest_path)
            except OSError as exc:
                winerr = getattr(exc, "winerror", None)
                if winerr in (5, 32, 33):
                    last_err = exc
                    cls._clear_readonly(dest_path)
                else:
                    raise

        # Fallback: overwrite destination file in-place (works when MoveFileExW is denied on Windows)
        if os.path.isfile(dest_path):
            cls._clear_readonly(dest_path)
            for delay in (0.0, 0.1, 0.25):
                if delay > 0:
                    time.sleep(delay)
                try:
                    with open(tmp_path, "rb") as src_f, open(dest_path, "r+b") as dst_f:
                        dst_f.seek(0)
                        while True:
                            chunk = src_f.read(65536)
                            if not chunk:
                                break
                            dst_f.write(chunk)
                        dst_f.truncate()
                        dst_f.flush()
                        try:
                            os.fsync(dst_f.fileno())
                        except OSError:
                            pass
                    cls._safe_remove(tmp_path)
                    return
                except OSError as exc:
                    last_err = exc
                    continue

        if isinstance(last_err, PermissionError) or getattr(last_err, "winerror", None) in (5, 32, 33):
            raise PermissionError(
                f"Windows ปฏิเสธสิทธิ์เขียนทับไฟล์ '{os.path.basename(dest_path)}' "
                f"(อาจเปิดค้างอยู่ในโปรแกรมอื่นบน PC เช่น Edge/Chrome/Adobe/Preview Pane หรือติดสิทธิ์โฟลเดอร์) "
                f"— กรุณาปิดโปรแกรมที่เปิดไฟล์นี้อยู่แล้วลองบันทึกใหม่ ({last_err})"
            ) from last_err
        if last_err is not None:
            raise last_err

    def save_file(
        self,
        parent_rel: str,
        name: str,
        writer: Callable[[BinaryIO], int],
    ) -> Optional[dict]:
        parent = self.resolve_path(parent_rel)
        if parent is None or not os.path.isdir(parent):
            return None
        dest = os.path.realpath(os.path.join(parent, name))
        try:
            if os.path.commonpath([self.root_dir, dest]) != self.root_dir:
                return None
        except ValueError:
            return None
        tmp = f"{dest}.pctmp_{secrets.token_hex(6)}"
        try:
            with open(tmp, "wb") as out:
                writer(out)
                out.flush()
            self._safe_replace_file(tmp, dest)
            st = os.stat(dest)
            rel = f"{parent_rel}/{name}" if parent_rel else name
            return self._to_item(dest, rel, name, st, False)
        except Exception:
            self._safe_remove(tmp)
            raise

    def rename(self, relative_path: str, new_name: str) -> Optional[dict]:
        src = self.resolve_path(relative_path)
        if src is None or not os.path.exists(src) or src == self.root_dir:
            return None
        parent_dir = os.path.dirname(src)
        dst = os.path.realpath(os.path.join(parent_dir, new_name))
        try:
            if os.path.commonpath([self.root_dir, dst]) != self.root_dir:
                return None
        except ValueError:
            return None
        if os.path.exists(dst):
            return None
        for delay in (0.0, 0.08, 0.2, 0.4):
            if delay > 0:
                time.sleep(delay)
            try:
                os.rename(src, dst)
                st = os.stat(dst)
                is_dir = os.path.isdir(dst)
                parent_rel = relative_path.rsplit("/", 1)[0] if "/" in relative_path else ""
                new_rel = f"{parent_rel}/{new_name}" if parent_rel else new_name
                return self._to_item(dst, new_rel, new_name, st, is_dir)
            except OSError:
                self._clear_readonly(src)
                continue
        return None

    def delete(self, relative_path: str) -> bool:
        target = self.resolve_path(relative_path)
        if target is None or not os.path.exists(target) or target == self.root_dir:
            return False

        def _on_rm_err(func, p, _exc_info):
            self._clear_readonly(p)
            func(p)

        for delay in (0.0, 0.08, 0.2, 0.4):
            if delay > 0:
                time.sleep(delay)
            try:
                if os.path.isdir(target):
                    shutil.rmtree(target, onerror=_on_rm_err)
                else:
                    self._clear_readonly(target)
                    os.remove(target)
                return True
            except FileNotFoundError:
                return True
            except OSError:
                continue
        return False

    def create_thumbnail_jpeg(self, relative_path: str, max_dim: int = 320) -> Optional[bytes]:
        target = self.resolve_path(relative_path)
        if target is None or not os.path.isfile(target):
            return None
        try:
            mtime_ms = int(os.stat(target).st_mtime * 1000)
        except OSError:
            return None

        cache_key = (target, mtime_ms, max_dim)
        with self._thumb_lock:
            cached = self._thumb_cache.get(cache_key)
            if cached is not None:
                self._thumb_cache.move_to_end(cache_key)
                return cached

        ext = os.path.splitext(target)[1].lower()
        jpeg_bytes: Optional[bytes] = None
        if ext in IMAGE_EXTS:
            jpeg_bytes = self._make_image_thumb(target, max_dim)
        elif ext in VIDEO_EXTS:
            jpeg_bytes = self._make_video_thumb(target, max_dim)

        if jpeg_bytes:
            with self._thumb_lock:
                self._thumb_cache[cache_key] = jpeg_bytes
                while len(self._thumb_cache) > self._max_thumb_cache:
                    self._thumb_cache.popitem(last=False)
        return jpeg_bytes

    @staticmethod
    def _make_image_thumb(file_path: str, max_dim: int) -> Optional[bytes]:
        try:
            with Image.open(file_path) as img:
                img = ImageOps.exif_transpose(img)
                if img.mode not in ("RGB", "L"):
                    img = img.convert("RGB")
                elif img.mode == "L":
                    img = img.convert("RGB")
                img.thumbnail((max_dim, max_dim), Image.Resampling.LANCZOS)
                buf = io.BytesIO()
                img.save(buf, format="JPEG", quality=82, optimize=True)
                return buf.getvalue()
        except Exception:
            return None

    @staticmethod
    def _make_video_thumb(file_path: str, max_dim: int) -> Optional[bytes]:
        ffmpeg = shutil.which("ffmpeg")
        if not ffmpeg:
            return None
        try:
            cmd = [
                ffmpeg,
                "-hide_banner",
                "-loglevel",
                "error",
                "-ss",
                "1",
                "-i",
                file_path,
                "-vframes",
                "1",
                "-vf",
                f"scale='min({max_dim},iw)':'min({max_dim},ih)':force_original_aspect_ratio=decrease",
                "-f",
                "image2pipe",
                "-vcodec",
                "mjpeg",
                "-q:v",
                "4",
                "-",
            ]
            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            res = subprocess.run(cmd, capture_output=True, timeout=3.0, creationflags=creationflags)
            if res.returncode == 0 and res.stdout:
                return res.stdout
        except Exception:
            pass
        return None


# ---------------------------------------------------------------------------
# Unified CloudRequestHandler (100% parity with Kotlin CloudRequestHandler.kt)
# ---------------------------------------------------------------------------

@dataclass
class CloudHttpRequest:
    method: str
    path: str
    query: str
    headers: Dict[str, str]
    content_length: int
    body_reader: Optional[Callable[[int], bytes]]
    remote_address: str = ""

    def header(self, name: str) -> Optional[str]:
        return self.headers.get(name.lower())


@dataclass
class CloudHttpResponse:
    status: int
    status_text: str
    headers: Dict[str, str]
    content_length: int
    body_bytes: Optional[bytes] = None
    body_stream: Optional[BinaryIO] = None
    bytes_to_send: int = 0

    def close(self) -> None:
        if self.body_stream is not None:
            try:
                self.body_stream.close()
            except Exception:
                pass
            self.body_stream = None


class _SseEventStream:
    """Thread-safe blocking byte stream for authenticated Server-Sent Events (/api/events)."""

    def __init__(self, on_close: Callable[["_SseEventStream"], None]):
        self._on_close = on_close
        self._q: "queue.Queue[Optional[bytes]]" = queue.Queue(maxsize=16)
        self._closed = threading.Event()
        self._buf = b""
        self._q.put(b": connected\n\n")

    def push(self, data: bytes) -> None:
        if not data or self._closed.is_set():
            return
        try:
            self._q.put_nowait(data)
        except queue.Full:
            pass

    def finish(self) -> None:
        if not self._closed.is_set():
            self._closed.set()
            try:
                self._q.put_nowait(None)
            except queue.Full:
                pass

    def read(self, size: int = 4096) -> bytes:
        if not self._buf:
            try:
                chunk = self._q.get(timeout=25.0)
            except queue.Empty:
                if self._closed.is_set():
                    return b""
                chunk = b": ping\n\n"
            if chunk is None:
                return b""
            self._buf = chunk
        out = self._buf[:size]
        self._buf = self._buf[size:]
        return out

    def close(self) -> None:
        self.finish()
        try:
            self._on_close(self)
        except Exception:
            pass


class CloudRequestHandler:
    DIR_CACHE_TTL_SEC = 30.0
    MAX_DIR_CACHE_ENTRIES = 40
    MAX_AUTH_FAILURES = 5
    AUTH_LOCKOUT_SEC = 60.0

    def __init__(
        self,
        storage_provider: Callable[[], Optional[LocalDiskCloudStorage]],
        config_provider: Callable[[], ServerConfig],
        tls_cert_sha256_provider: Callable[[], str] = lambda: "",
        started_at_provider: Callable[[], int] = lambda: int(time.time() * 1000),
        on_log: Callable[[str], None] = lambda _m: None,
        on_bytes_transferred: Callable[[int], None] = lambda _n: None,
    ):
        self.storage_provider = storage_provider
        self.config_provider = config_provider
        self.tls_cert_sha256_provider = tls_cert_sha256_provider
        self.started_at_provider = started_at_provider
        self.on_log = on_log
        self.on_bytes_transferred = on_bytes_transferred

        self._dir_lock = threading.Lock()
        self._dir_cache: Dict[str, Tuple[int, List[dict], float]] = {}

        self._auth_lock = threading.Lock()
        self._auth_failures: Dict[str, Tuple[int, float, float]] = {}

        self._sse_lock = threading.Lock()
        self._sse_streams: List[_SseEventStream] = []
        self._shutdown_notified = False
        self._shutdown_reason = "เซิร์ฟเวอร์ปิดการทำงานแล้ว"

    def notify_shutdown(self, reason: str = "เซิร์ฟเวอร์ปิดการทำงานแล้ว") -> int:
        with self._sse_lock:
            self._shutdown_reason = reason
            if self._shutdown_notified:
                return 0
            self._shutdown_notified = True
            streams = list(self._sse_streams)
            self._sse_streams.clear()
        if not streams:
            return 0
        payload = json.dumps({"type": "server_shutdown", "message": reason}, ensure_ascii=False)
        frame = f"event: shutdown\ndata: {payload}\n\n".encode("utf-8")
        for st in streams:
            st.push(frame)
            st.finish()
        return len(streams)

    def _invalidate_dir_cache(self, path: str) -> None:
        clean = path.strip("/")
        parent = clean.rsplit("/", 1)[0] if "/" in clean else ""
        prefix = f"{clean}/" if clean else ""
        with self._dir_lock:
            self._dir_cache.pop(clean, None)
            self._dir_cache.pop(parent, None)
            if prefix:
                for k in [k for k in self._dir_cache if k.startswith(prefix)]:
                    self._dir_cache.pop(k, None)

    def _list_sorted_cached(
        self, storage: LocalDiskCloudStorage, safe_path: str, force_refresh: bool
    ) -> Optional[List[dict]]:
        sid = id(storage)
        now = time.monotonic()
        if not force_refresh:
            with self._dir_lock:
                cached = self._dir_cache.get(safe_path)
                if cached and cached[0] == sid and (now - cached[2]) <= self.DIR_CACHE_TTL_SEC:
                    return cached[1]
        raw = storage.list_files(safe_path)
        if raw is None:
            return None
        raw.sort(key=lambda it: (0 if it["isDirectory"] else 1, it["name"].lower()))
        with self._dir_lock:
            if len(self._dir_cache) >= self.MAX_DIR_CACHE_ENTRIES and safe_path not in self._dir_cache:
                self._dir_cache.clear()
            self._dir_cache[safe_path] = (sid, raw, time.monotonic())
        return raw

    @staticmethod
    def _normalize_client_key(remote_address: str) -> str:
        raw = (remote_address or "").strip() or "unknown"
        return raw.lstrip("/").rsplit(":", 1)[0] if ":" in raw and not raw.startswith("[") else raw

    def _remaining_lockout_sec(self, client_key: str) -> int:
        now = time.monotonic()
        with self._auth_lock:
            entry = self._auth_failures.get(client_key)
            if not entry:
                return 0
            _, _, locked_until = entry
            if locked_until > now:
                return int(locked_until - now) + 1
            return 0

    def _record_auth_failure(self, client_key: str) -> bool:
        now = time.monotonic()
        with self._auth_lock:
            if len(self._auth_failures) > 512:
                for k in [k for k, v in self._auth_failures.items() if now - v[1] > self.AUTH_LOCKOUT_SEC * 2]:
                    self._auth_failures.pop(k, None)
            count, win_start, locked_until = self._auth_failures.get(client_key, (0, now, 0.0))
            if now - win_start > self.AUTH_LOCKOUT_SEC:
                count = 0
                win_start = now
            count += 1
            just_locked = False
            if count >= self.MAX_AUTH_FAILURES:
                locked_until = now + self.AUTH_LOCKOUT_SEC
                just_locked = True
            self._auth_failures[client_key] = (count, win_start, locked_until)
            return just_locked

    def _clear_auth_failures(self, client_key: str) -> None:
        with self._auth_lock:
            self._auth_failures.pop(client_key, None)

    @staticmethod
    def _is_authorized(request: CloudHttpRequest, query_params: Dict[str, str], expected_pin: str) -> bool:
        expected = (expected_pin or "").strip()
        if not expected:
            return True
        raw_hdr = (request.header(HEADER_TOKEN) or "").strip()
        dec_hdr = url_decode(raw_hdr) if raw_hdr else ""
        tok_q = (query_params.get("token") or "").strip()
        return (
            constant_time_equals(raw_hdr, expected)
            or constant_time_equals(dec_hdr, expected)
            or constant_time_equals(tok_q, expected)
        )

    @staticmethod
    def _base_headers() -> Dict[str, str]:
        return {
            "X-Content-Type-Options": "nosniff",
            "Referrer-Policy": "no-referrer",
        }

    def _json_response(
        self,
        status: int,
        status_text: str,
        obj: dict,
        use_gzip: bool = False,
    ) -> CloudHttpResponse:
        raw_bytes = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        headers = self._base_headers()
        headers["Content-Type"] = "application/json; charset=utf-8"
        headers["Cache-Control"] = "no-store"
        if use_gzip and len(raw_bytes) >= 1024:
            compressed = gzip.compress(raw_bytes, compresslevel=6)
            if len(compressed) < len(raw_bytes):
                headers["Content-Encoding"] = "gzip"
                headers["Vary"] = "Accept-Encoding"
                return CloudHttpResponse(status, status_text, headers, len(compressed), body_bytes=compressed)
        return CloudHttpResponse(status, status_text, headers, len(raw_bytes), body_bytes=raw_bytes)

    def _bytes_response(
        self,
        status: int,
        status_text: str,
        content_type: str,
        data: bytes,
        extra_headers: Optional[Dict[str, str]] = None,
    ) -> CloudHttpResponse:
        headers = self._base_headers()
        headers["Content-Type"] = content_type
        if extra_headers:
            headers.update(extra_headers)
        return CloudHttpResponse(status, status_text, headers, len(data), body_bytes=data)

    def handle(self, request: CloudHttpRequest) -> CloudHttpResponse:
        raw_method = request.method.upper()
        is_head = raw_method == "HEAD"
        eff_method = "GET" if is_head else raw_method
        path = request.path
        cfg = self.config_provider()

        if raw_method == "OPTIONS":
            return CloudHttpResponse(204, "No Content", self._base_headers(), 0, body_bytes=b"")

        try:
            qparams = parse_query_params(request.query)

            if eff_method == "GET" and path == "/api/ping":
                return self._json_response(
                    200,
                    "OK",
                    {"ok": True, "app": "PocketCloud", "deviceName": cfg.device_name},
                )

            client_key = self._normalize_client_key(request.remote_address)
            lock_sec = self._remaining_lockout_sec(client_key)
            if lock_sec > 0:
                return self._json_response(
                    429,
                    "Too Many Requests",
                    {"ok": False, "message": f"ใส่รหัส PIN ผิดหลายครั้งเกินไป กรุณารอ {lock_sec} วินาทีแล้วลองใหม่"},
                )

            if not self._is_authorized(request, qparams, cfg.access_pin):
                just_locked = self._record_auth_failure(client_key)
                suffix = " (ล็อกชั่วคราว 60 วินาทีเพื่อป้องกันการสุ่มรหัส)" if just_locked else ""
                self.on_log(f"ปฏิเสธการเชื่อมต่อ (PIN ไม่ถูกต้อง) จาก {client_key}{suffix}")
                return self._json_response(401, "Unauthorized", {"ok": False, "message": "รหัส PIN ไม่ถูกต้อง"})
            self._clear_auth_failures(client_key)

            storage = self.storage_provider()
            if storage is None:
                return self._json_response(
                    503,
                    "Service Unavailable",
                    {"ok": False, "message": "ยังไม่ได้เลือกโฟลเดอร์ที่แชร์"},
                )

            if eff_method == "GET" and path == "/api/info":
                info = {
                    "deviceName": cfg.device_name,
                    "rootFolderName": storage.get_root_name(),
                    "allowWrite": cfg.allow_write,
                    "version": PROTOCOL_VERSION,
                    "startedAt": self.started_at_provider(),
                    "tlsCertSha256": normalize_fingerprint(self.tls_cert_sha256_provider()),
                }
                self.on_log(f"เชื่อมต่อสำเร็จ: {request.remote_address or 'client'}")
                return self._json_response(200, "OK", info)

            if eff_method == "GET" and path == "/api/events":
                sse_headers = self._base_headers()
                sse_headers["Content-Type"] = "text/event-stream; charset=utf-8"
                sse_headers["Cache-Control"] = "no-cache, no-store"
                sse_headers["X-Accel-Buffering"] = "no"
                with self._sse_lock:
                    already = self._shutdown_notified
                    reason = self._shutdown_reason
                    if not already:
                        def _on_close(st_ref) -> None:
                            with self._sse_lock:
                                try:
                                    self._sse_streams.remove(st_ref)
                                except ValueError:
                                    pass
                        stream = _SseEventStream(on_close=_on_close)
                        self._sse_streams.append(stream)
                if already:
                    payload = json.dumps({"type": "server_shutdown", "message": reason}, ensure_ascii=False)
                    data = f"event: shutdown\ndata: {payload}\n\n".encode("utf-8")
                    return CloudHttpResponse(200, "OK", sse_headers, len(data), body_bytes=data)
                return CloudHttpResponse(200, "OK", sse_headers, -1, body_stream=stream, bytes_to_send=-1)

            if eff_method == "GET" and path == "/api/files":
                safe_path = normalize_safe_path(qparams.get("path"))
                if safe_path is None:
                    return self._json_response(400, "Bad Request", {"ok": False, "message": "เส้นทางไฟล์ไม่ถูกต้อง"})
                force_refresh = qparams.get("refresh") in ("1", "true", "True")
                sorted_items = self._list_sorted_cached(storage, safe_path, force_refresh)
                if sorted_items is None:
                    return self._json_response(404, "Not Found", {"ok": False, "message": f"ไม่พบโฟลเดอร์: {safe_path}"})
                q = (qparams.get("q") or "").strip().lower()
                matched = [it for it in sorted_items if q in it["name"].lower()] if q else sorted_items
                sort_key = (qparams.get("sort") or "").strip().lower()
                if sort_key == "name_desc":
                    dirs = [it for it in matched if it["isDirectory"]]
                    files = [it for it in matched if not it["isDirectory"]]
                    dirs.sort(key=lambda it: it["name"].lower(), reverse=True)
                    files.sort(key=lambda it: it["name"].lower(), reverse=True)
                    ordered = dirs + files
                elif sort_key == "date_desc":
                    ordered = sorted(matched, key=lambda it: (0 if it["isDirectory"] else 1, -int(it["lastModified"]), it["name"].lower()))
                elif sort_key == "date_asc":
                    ordered = sorted(matched, key=lambda it: (0 if it["isDirectory"] else 1, int(it["lastModified"]), it["name"].lower()))
                elif sort_key == "size_desc":
                    ordered = sorted(matched, key=lambda it: (0 if it["isDirectory"] else 1, -int(it["size"]), it["name"].lower()))
                elif sort_key == "size_asc":
                    ordered = sorted(matched, key=lambda it: (0 if it["isDirectory"] else 1, int(it["size"]), it["name"].lower()))
                else:
                    ordered = matched
                total = len(ordered)
                try:
                    offset = max(0, min(total, int(qparams.get("offset") or "0")))
                except ValueError:
                    offset = 0
                try:
                    limit = max(0, int(qparams.get("limit") or "0"))
                except ValueError:
                    limit = 0
                if limit > 0:
                    page_items = ordered[offset : min(offset + limit, total)]
                elif offset > 0:
                    page_items = ordered[offset:]
                else:
                    page_items = ordered
                has_more = limit > 0 and (offset + len(page_items)) < total
                if offset == 0:
                    self.on_log(f"เปิดดูโฟลเดอร์ /{safe_path} ({total} รายการ)")
                accepts_gzip = "gzip" in (request.header("accept-encoding") or "").lower()
                return self._json_response(
                    200,
                    "OK",
                    {
                        "path": safe_path,
                        "items": page_items,
                        "total": total,
                        "offset": offset,
                        "hasMore": has_more,
                    },
                    use_gzip=accepts_gzip,
                )

            if eff_method == "GET" and path == "/api/download":
                return self._handle_download(storage, qparams, request, is_head)

            if eff_method == "GET" and path == "/api/thumbnail":
                safe_path = normalize_safe_path(qparams.get("path"))
                if safe_path is None:
                    return self._json_response(400, "Bad Request", {"ok": False, "message": "เส้นทางไฟล์ไม่ถูกต้อง"})
                try:
                    max_dim = max(128, min(1920, int(qparams.get("size") or "320")))
                except ValueError:
                    max_dim = 320
                jpeg = storage.create_thumbnail_jpeg(safe_path, max_dim)
                if not jpeg:
                    return self._json_response(404, "Not Found", {"ok": False, "message": "ไม่สามารถสร้างรูปตัวอย่างได้"})
                self.on_bytes_transferred(len(jpeg))
                return self._bytes_response(
                    200,
                    "OK",
                    "image/jpeg",
                    jpeg,
                    {"Cache-Control": "private, max-age=300"},
                )

            if raw_method == "POST" and path == "/api/mkdir":
                if not cfg.allow_write:
                    return self._json_response(403, "Forbidden", {"ok": False, "message": "เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว"})
                parent_path = normalize_safe_path(qparams.get("path"))
                if parent_path is None:
                    return self._json_response(400, "Bad Request", {"ok": False, "message": "เส้นทางโฟลเดอร์ไม่ถูกต้อง"})
                folder_name = (qparams.get("name") or "").strip()
                if not is_safe_single_name(folder_name):
                    return self._json_response(400, "Bad Request", {"ok": False, "message": "ชื่อโฟลเดอร์ไม่ถูกต้อง"})
                created = storage.create_directory(parent_path, folder_name)
                if created is None:
                    return self._json_response(500, "Internal Server Error", {"ok": False, "message": "สร้างโฟลเดอร์ไม่สำเร็จ"})
                self._invalidate_dir_cache(parent_path)
                self.on_log(f"สร้างโฟลเดอร์: {created['path']}")
                return self._json_response(201, "Created", created)

            if raw_method in ("POST", "PUT") and path == "/api/upload":
                if not cfg.allow_write:
                    return self._json_response(403, "Forbidden", {"ok": False, "message": "เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว"})
                parent_path = normalize_safe_path(qparams.get("path"))
                if parent_path is None:
                    return self._json_response(400, "Bad Request", {"ok": False, "message": "เส้นทางโฟลเดอร์ไม่ถูกต้อง"})
                file_name = (qparams.get("name") or "").strip()
                if not is_safe_single_name(file_name):
                    return self._json_response(400, "Bad Request", {"ok": False, "message": "ชื่อไฟล์ไม่ถูกต้อง"})

                total_written = 0

                def _write_body(out: BinaryIO) -> int:
                    nonlocal total_written
                    if request.body_reader is None:
                        return 0
                    rem = request.content_length if request.content_length >= 0 else None
                    while rem is None or rem > 0:
                        to_read = 65536 if rem is None else min(65536, rem)
                        chunk = request.body_reader(to_read)
                        if not chunk:
                            break
                        out.write(chunk)
                        n = len(chunk)
                        total_written += n
                        self.on_bytes_transferred(n)
                        if rem is not None:
                            rem -= n
                    if request.content_length >= 0 and total_written != request.content_length:
                        raise EOFError(f"อัปโหลดไฟล์ไม่ครบ ({total_written} / {request.content_length} bytes)")
                    out.flush()
                    return total_written

                saved = storage.save_file(parent_path, file_name, _write_body)
                if saved is None:
                    return self._json_response(500, "Internal Server Error", {"ok": False, "message": "บันทึกไฟล์ไม่สำเร็จ"})
                self._invalidate_dir_cache(parent_path)
                self.on_log(f"รับไฟล์อัปโหลด: {saved['path']} ({format_file_size(total_written)})")
                return self._json_response(201, "Created", saved)

            if raw_method == "POST" and path == "/api/rename":
                if not cfg.allow_write:
                    return self._json_response(403, "Forbidden", {"ok": False, "message": "เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว"})
                safe_path = normalize_safe_path(qparams.get("path"))
                if safe_path is None or not safe_path:
                    return self._json_response(400, "Bad Request", {"ok": False, "message": "เส้นทางไฟล์ไม่ถูกต้อง"})
                new_name = (qparams.get("name") or "").strip()
                if not is_safe_single_name(new_name):
                    return self._json_response(400, "Bad Request", {"ok": False, "message": "ชื่อใหม่ไม่ถูกต้อง"})
                renamed = storage.rename(safe_path, new_name)
                if renamed is None:
                    return self._json_response(
                        500,
                        "Internal Server Error",
                        {"ok": False, "message": "เปลี่ยนชื่อไม่สำเร็จ หรือมีชื่อซ้ำอยู่แล้ว"},
                    )
                self._invalidate_dir_cache(safe_path)
                self._invalidate_dir_cache(renamed["path"])
                self.on_log(f"เปลี่ยนชื่อ: {safe_path} -> {renamed['path']}")
                return self._json_response(200, "OK", renamed)

            if raw_method == "DELETE" and path == "/api/file":
                if not cfg.allow_write:
                    return self._json_response(403, "Forbidden", {"ok": False, "message": "เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว"})
                safe_path = normalize_safe_path(qparams.get("path"))
                if safe_path is None or not safe_path:
                    return self._json_response(400, "Bad Request", {"ok": False, "message": "เส้นทางไฟล์ไม่ถูกต้อง"})
                if not storage.delete(safe_path):
                    return self._json_response(404, "Not Found", {"ok": False, "message": f"ไม่พบไฟล์หรือลบไม่สำเร็จ: {safe_path}"})
                self._invalidate_dir_cache(safe_path)
                self.on_log(f"ลบรายการ: {safe_path}")
                return self._json_response(200, "OK", {"ok": True, "message": "ลบสำเร็จ"})

            return self._json_response(404, "Not Found", {"ok": False, "message": f"ไม่พบเส้นทาง API: {path}"})

        except Exception as exc:
            self.on_log(f"เกิดข้อผิดพลาดที่ {path}: {exc}")
            return self._json_response(500, "Internal Server Error", {"ok": False, "message": str(exc)})

    def _handle_download(
        self,
        storage: LocalDiskCloudStorage,
        qparams: Dict[str, str],
        request: CloudHttpRequest,
        is_head: bool,
    ) -> CloudHttpResponse:
        safe_path = normalize_safe_path(qparams.get("path"))
        if safe_path is None or not safe_path:
            return self._json_response(400, "Bad Request", {"ok": False, "message": "เส้นทางไฟล์ไม่ถูกต้อง"})
        opened = storage.open_file(safe_path)
        if opened is None:
            return self._json_response(404, "Not Found", {"ok": False, "message": f"ไม่พบไฟล์: {safe_path}"})
        item, fh = opened
        total_size = int(item["size"])
        mime = item["mimeType"] or guess_mime_type(item["name"])
        enc_name = url_encode(item["name"])

        if is_head:
            fh.close()
            headers = self._base_headers()
            headers["Content-Type"] = mime
            headers["Accept-Ranges"] = "bytes"
            headers["Content-Disposition"] = f"inline; filename*=UTF-8''{enc_name}"
            return CloudHttpResponse(200, "OK", headers, max(0, total_size), body_bytes=b"")

        range_hdr = (request.header("range") or "").strip()
        if range_hdr and total_size > 0 and range_hdr.lower().startswith("bytes="):
            spec = range_hdr[6:].split(",", 1)[0].strip()
            if "-" not in spec:
                fh.close()
                return self._range_not_satisfiable(total_size)
            start_str, end_str = spec.split("-", 1)
            start_str = start_str.strip()
            end_str = end_str.strip()
            try:
                if not start_str:
                    suffix_len = int(end_str)
                    if suffix_len <= 0:
                        fh.close()
                        return self._range_not_satisfiable(total_size)
                    start = max(0, total_size - suffix_len)
                    end = total_size - 1
                else:
                    start = int(start_str)
                    end = total_size - 1 if not end_str else min(int(end_str), total_size - 1)
            except ValueError:
                fh.close()
                return self._range_not_satisfiable(total_size)

            if start < 0 or start >= total_size or end < start:
                fh.close()
                return self._range_not_satisfiable(total_size)

            fh.seek(start)
            length = end - start + 1
            headers = self._base_headers()
            headers["Content-Type"] = mime
            headers["Accept-Ranges"] = "bytes"
            headers["Content-Range"] = f"bytes {start}-{end}/{total_size}"
            headers["Content-Disposition"] = f"inline; filename*=UTF-8''{enc_name}"
            return CloudHttpResponse(
                status=206,
                status_text="Partial Content",
                headers=headers,
                content_length=length,
                body_stream=fh,
                bytes_to_send=length,
            )

        self.on_log(f"ดาวน์โหลดไฟล์: {item['name']} ({format_file_size(total_size)})")
        headers = self._base_headers()
        headers["Content-Type"] = mime
        headers["Accept-Ranges"] = "bytes"
        headers["Content-Disposition"] = f"attachment; filename*=UTF-8''{enc_name}"
        return CloudHttpResponse(
            status=200,
            status_text="OK",
            headers=headers,
            content_length=total_size,
            body_stream=fh,
            bytes_to_send=total_size,
        )

    def _range_not_satisfiable(self, total_size: int) -> CloudHttpResponse:
        headers = self._base_headers()
        headers["Content-Range"] = f"bytes */{total_size}"
        return CloudHttpResponse(416, "Range Not Satisfiable", headers, 0, body_bytes=b"")


# ---------------------------------------------------------------------------
# Multi-Threaded Embedded HTTPS/HTTP/1.1 Server with Chunked Upload Support
# ---------------------------------------------------------------------------

class _ChunkedBodyReader:
    """Streams HTTP/1.1 Transfer-Encoding: chunked request bodies without buffering into RAM."""

    def __init__(self, rfile: BinaryIO):
        self._rfile = rfile
        self._buf = bytearray()
        self._eof = False

    def read(self, n: int) -> bytes:
        while len(self._buf) < n and not self._eof:
            size_line = self._rfile.readline(8192)
            if not size_line:
                self._eof = True
                break
            chunk_len = int(size_line.strip().split(b";", 1)[0], 16)
            if chunk_len == 0:
                while True:
                    tr = self._rfile.readline(8192)
                    if not tr or tr in (b"\r\n", b"\n"):
                        break
                self._eof = True
                break
            rem = chunk_len
            while rem > 0:
                piece = self._rfile.read(min(65536, rem))
                if not piece:
                    raise EOFError("Truncated chunked upload")
                self._buf.extend(piece)
                rem -= len(piece)
            self._rfile.readline(8192)  # trailing CRLF
        if not self._buf:
            return b""
        out = bytes(self._buf[:n])
        del self._buf[:n]
        return out


class _ThreadedTcpServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


class EmbeddedHttpsServer:
    def __init__(
        self,
        port: int,
        handler: CloudRequestHandler,
        ssl_context: Optional[ssl.SSLContext] = None,
        on_active_connections: Callable[[int], None] = lambda _n: None,
        on_bytes_transferred: Callable[[int], None] = lambda _n: None,
    ):
        self.preferred_port = port
        self.handler = handler
        self.ssl_context = ssl_context
        self.on_active_connections = on_active_connections
        self.on_bytes_transferred = on_bytes_transferred

        self.actual_port: int = 0
        self._httpd: Optional[_ThreadedTcpServer] = None
        self._thread: Optional[threading.Thread] = None
        self._conn_lock = threading.Lock()
        self._active_conns = 0

    def start(self) -> int:
        candidates = (
            [self.preferred_port, self.preferred_port + 1, self.preferred_port + 2, 0]
            if self.preferred_port > 0
            else [0]
        )
        parent = self

        class _ReqHandler(socketserver.BaseRequestHandler):
            def handle(self) -> None:
                parent._serve_socket(self.request, self.client_address)

        last_err: Optional[Exception] = None
        for p in candidates:
            if p > 65535:
                continue
            try:
                srv = _ThreadedTcpServer(("0.0.0.0", p), _ReqHandler)
                self._httpd = srv
                self.actual_port = srv.server_address[1]
                break
            except OSError as e:
                last_err = e
        if self._httpd is None:
            raise OSError(f"ไม่สามารถเปิดพอร์ต {self.preferred_port} ได้: {last_err}")

        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)
        self._thread.start()
        return self.actual_port

    def stop(self) -> None:
        try:
            notified = self.handler.notify_shutdown("เซิร์ฟเวอร์ปิดการทำงานแล้ว")
            if notified > 0:
                time.sleep(0.15)
        except Exception:
            pass
        srv = self._httpd
        self._httpd = None
        if srv is not None:
            try:
                srv.shutdown()
            except Exception:
                pass
            try:
                srv.server_close()
            except Exception:
                pass

    def _inc_conns(self, delta: int) -> None:
        with self._conn_lock:
            self._active_conns = max(0, self._active_conns + delta)
            cur = self._active_conns
        try:
            self.on_active_connections(cur)
        except Exception:
            pass

    def _serve_socket(self, raw_sock: socket.socket, client_addr: Tuple[str, int]) -> None:
        self._inc_conns(1)
        conn: socket.socket = raw_sock
        try:
            conn.settimeout(60.0)
            try:
                conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass

            if self.ssl_context is not None:
                try:
                    conn = self.ssl_context.wrap_socket(raw_sock, server_side=True)
                except ssl.SSLError:
                    return

            rfile = conn.makefile("rb", buffering=65536)
            req_line_raw = rfile.readline(16384)
            if not req_line_raw:
                return
            req_line = req_line_raw.decode("utf-8", errors="replace").strip()
            parts = req_line.split(" ")
            if len(parts) < 2:
                return
            method = parts[0].strip()
            target = parts[1].strip()
            path, _, query = target.partition("?")

            headers: Dict[str, str] = {}
            for _ in range(128):
                line_raw = rfile.readline(16384)
                if not line_raw or line_raw in (b"\r\n", b"\n"):
                    break
                line = line_raw.decode("utf-8", errors="replace").strip()
                if ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()

            if headers.get("expect", "").lower() == "100-continue":
                conn.sendall(b"HTTP/1.1 100 Continue\r\n\r\n")

            is_chunked = "chunked" in headers.get("transfer-encoding", "").lower()
            if is_chunked:
                content_length = -1
                body_reader: Optional[Callable[[int], bytes]] = _ChunkedBodyReader(rfile).read
            else:
                try:
                    content_length = int(headers.get("content-length", "0") or "0")
                except ValueError:
                    content_length = 0
                body_reader = rfile.read if content_length > 0 else None

            req = CloudHttpRequest(
                method=method,
                path=path,
                query=query,
                headers=headers,
                content_length=content_length,
                body_reader=body_reader,
                remote_address=f"{client_addr[0]}:{client_addr[1]}",
            )
            resp = self.handler.handle(req)
            try:
                hdr_lines = [f"HTTP/1.1 {resp.status} {resp.status_text}"]
                for k, v in resp.headers.items():
                    hdr_lines.append(f"{k}: {v}")
                if resp.content_length >= 0:
                    hdr_lines.append(f"Content-Length: {resp.content_length}")
                hdr_lines.append("Connection: close")
                conn.sendall(("\r\n".join(hdr_lines) + "\r\n\r\n").encode("ascii", errors="ignore"))

                if method.upper() != "HEAD":
                    if resp.body_bytes is not None:
                        if resp.body_bytes:
                            conn.sendall(resp.body_bytes)
                    elif resp.body_stream is not None:
                        rem = resp.bytes_to_send
                        if rem < 0:
                            conn.settimeout(30.0)
                            while True:
                                chunk = resp.body_stream.read(4096)
                                if not chunk:
                                    break
                                conn.sendall(chunk)
                        else:
                            while rem > 0:
                                chunk = resp.body_stream.read(min(65536, rem))
                                if not chunk:
                                    break
                                conn.sendall(chunk)
                                rem -= len(chunk)
                                self.on_bytes_transferred(len(chunk))
            finally:
                resp.close()
        except Exception:
            pass
        finally:
            try:
                conn.close()
            except Exception:
                pass
            self._inc_conns(-1)
