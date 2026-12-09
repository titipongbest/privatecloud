"""
PocketCloud Built-in WebDAV Virtual Drive Bridge for Windows File Explorer.
- Pure Python standard library (zero external drivers required)
- Binds strictly to 127.0.0.1:<ephemeral_port> (local machine only)
- Proxies all file operations over the active PocketCloud TLS-pinned / E2EE session
- Full RFC 4918 WebDAV support required by Windows Explorer, PDF editors & Microsoft Office:
  OPTIONS, PROPFIND (Depth 0/1), PROPPATCH, GET (+ Range 206), HEAD, PUT (streaming up to 4 GB),
  MKCOL, DELETE, MOVE (in-place server rename or cross-folder move), COPY, LOCK, UNLOCK
- Windows WebClient 4 GB limit detector & 1-click elevated registry upgrader
  (FileSizeLimitInBytes = 0xFFFFFFFF, SendReceiveTimeoutInSec = 3600, FileAttributesLimitInBytes = 16 MB)
"""
from __future__ import annotations

import atexit
import datetime
import email.utils
import hashlib
import http.server
import os
import platform
import re
import socket
import subprocess
import threading
import time
import urllib.parse
import uuid
import xml.sax.saxutils as saxutils
from typing import Callable, Dict, Iterator, List, Optional, Set, Tuple

from pocketcloud_api import CloudApiClient, CloudApiError, CloudItem

WINDOWS_WEBDAV_4GB_LIMIT = 0xFFFFFFFF  # 4,294,967,295 bytes (~4 GB max DWORD for Windows WebClient)
WINDOWS_WEBDAV_DEFAULT_50MB = 50_000_000
VIRTUAL_QUOTA_AVAILABLE_BYTES = 100 * 1024 * 1024 * 1024  # Report 100 GB virtual free space to Explorer

_CREATE_NO_WINDOW = 0x08000000 if platform.system() == "Windows" else 0


# ---------------------------------------------------------------------------
# Windows WebClient Registry & Drive Letter Helpers
# ---------------------------------------------------------------------------

def get_windows_webdav_limit_bytes() -> Optional[int]:
    """Reads HKLM\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters\\FileSizeLimitInBytes."""
    if platform.system() != "Windows":
        return None
    try:
        import winreg  # type: ignore

        key_path = r"SYSTEM\CurrentControlSet\Services\WebClient\Parameters"
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, key_path, 0, winreg.KEY_READ) as key:
            val, _reg_type = winreg.QueryValueEx(key, "FileSizeLimitInBytes")
            return int(val) & 0xFFFFFFFF
    except FileNotFoundError:
        return WINDOWS_WEBDAV_DEFAULT_50MB
    except Exception:
        return None


def is_windows_4gb_limit_enabled() -> bool:
    limit = get_windows_webdav_limit_bytes()
    return bool(limit is not None and limit >= 4_000_000_000)


def apply_windows_4gb_limit() -> Tuple[bool, str]:
    """
    Triggers a single Windows UAC-elevated PowerShell command to raise Windows WebClient
    limits to 4 GB (0xFFFFFFFF), increase timeout to 3600s, raise attribute limit to 16 MB,
    and restart the WebClient service immediately without requiring a reboot.
    """
    if platform.system() != "Windows":
        return False, "รองรับเฉพาะระบบปฏิบัติการ Windows"

    ps_script = (
        "$p = 'HKLM:\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters'; "
        "if (-not (Test-Path $p)) { New-Item -Path $p -Force | Out-Null }; "
        "Set-ItemProperty -Path $p -Name 'FileSizeLimitInBytes' -Type DWord -Value 4294967295; "
        "Set-ItemProperty -Path $p -Name 'SendReceiveTimeoutInSec' -Type DWord -Value 3600; "
        "Set-ItemProperty -Path $p -Name 'FileAttributesLimitInBytes' -Type DWord -Value 16000000; "
        "Set-Service -Name 'WebClient' -StartupType Automatic -ErrorAction SilentlyContinue; "
        "Restart-Service -Name 'WebClient' -Force -ErrorAction SilentlyContinue"
    )
    params = f'-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -Command "{ps_script}"'

    try:
        import ctypes
        from ctypes import wintypes

        class SHELLEXECUTEINFOW(ctypes.Structure):
            _fields_ = [
                ("cbSize", wintypes.DWORD),
                ("fMask", wintypes.ULONG),
                ("hwnd", wintypes.HWND),
                ("lpVerb", wintypes.LPCWSTR),
                ("lpFile", wintypes.LPCWSTR),
                ("lpParameters", wintypes.LPCWSTR),
                ("lpDirectory", wintypes.LPCWSTR),
                ("nShow", ctypes.c_int),
                ("hInstApp", wintypes.HINSTANCE),
                ("lpIDList", ctypes.c_void_p),
                ("lpClass", wintypes.LPCWSTR),
                ("hkeyClass", wintypes.HKEY),
                ("dwHotKey", wintypes.DWORD),
                ("hIcon", wintypes.HANDLE),
                ("hProcess", wintypes.HANDLE),
            ]

        SEE_MASK_NOCLOSEPROCESS = 0x00000040
        sei = SHELLEXECUTEINFOW()
        sei.cbSize = ctypes.sizeof(SHELLEXECUTEINFOW)
        sei.fMask = SEE_MASK_NOCLOSEPROCESS
        sei.lpVerb = "runas"
        sei.lpFile = "powershell.exe"
        sei.lpParameters = params
        sei.nShow = 0  # SW_HIDE

        ok = ctypes.windll.shell32.ShellExecuteExW(ctypes.byref(sei))
        if not ok:
            return False, "ผู้ใช้ยกเลิกคำขอสิทธิ์ผู้ดูแลระบบ (UAC)"

        if sei.hProcess:
            ctypes.windll.kernel32.WaitForSingleObject(sei.hProcess, 20000)
            ctypes.windll.kernel32.CloseHandle(sei.hProcess)

        # Verify the registry value actually updated
        for _ in range(10):
            if is_windows_4gb_limit_enabled():
                return True, "ขยายเพดานไฟล์ WebDAV เป็น 4 GB และรีสตาร์ทบริการ WebClient เรียบร้อยแล้ว!"
            time.sleep(0.25)
        return False, "ไม่สามารถยืนยันค่า Registry 4 GB ได้ กรุณาลองกดอนุญาต UAC อีกครั้ง"
    except Exception as exc:
        return False, f"ไม่สามารถตั้งค่าเพดาน 4 GB ได้: {exc}"


def list_available_drive_letters() -> List[str]:
    """Returns unused Windows drive letters prioritized from P:..Z: then M:..O:, G:..L:."""
    preferred = [f"{ch}:" for ch in "PQRSTUVWXYZMNOGHIJKL"]
    if platform.system() != "Windows":
        return preferred
    used = set()
    try:
        import ctypes

        mask = ctypes.windll.kernel32.GetLogicalDrives()
        for idx in range(26):
            if mask & (1 << idx):
                used.add(f"{chr(ord('A') + idx)}:")
    except Exception:
        for d in preferred:
            if os.path.exists(d + "\\"):
                used.add(d)
    free = [d for d in preferred if d not in used]
    return free or ["P:", "Q:", "R:", "Z:"]


def _set_windows_drive_label(port: int, label: str) -> None:
    """Sets a friendly drive name in Windows File Explorer under HKCU (no admin required)."""
    if platform.system() != "Windows":
        return
    try:
        import winreg  # type: ignore

        reg_path = rf"Software\Microsoft\Windows\CurrentVersion\Explorer\MountPoints2\##localhost@{port}#DavWWWRoot"
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, reg_path) as key:
            winreg.SetValueEx(key, "_LabelFromReg", 0, winreg.REG_SZ, label)
    except Exception:
        pass


def _remove_windows_drive_label(port: int) -> None:
    """Removes the HKCU MountPoints2 friendly label key for a disconnected PocketCloud WebDAV port."""
    if platform.system() != "Windows" or not port:
        return
    try:
        import winreg  # type: ignore

        parent_path = r"Software\Microsoft\Windows\CurrentVersion\Explorer\MountPoints2"
        key_name = f"##localhost@{port}#DavWWWRoot"
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, parent_path, 0, winreg.KEY_ALL_ACCESS) as parent_key:
            try:
                winreg.DeleteKey(parent_key, key_name)
            except OSError:
                pass
    except Exception:
        pass


def _notify_explorer_drive_removed(letter: str) -> None:
    """Notifies Windows Shell / File Explorer immediately that a mapped drive letter was removed."""
    if platform.system() != "Windows" or not letter:
        return
    try:
        import ctypes
        from ctypes import wintypes

        clean = letter.strip().upper().rstrip("\\/")
        if len(clean) == 1:
            clean = f"{clean}:"
        drive_root = f"{clean}\\"
        SHCNE_DRIVEREMOVED = 0x00000080
        SHCNF_PATHW = 0x0005
        SHCNF_FLUSH = 0x1000
        shell32 = ctypes.windll.shell32
        shell32.SHChangeNotify.argtypes = [ctypes.c_long, wintypes.UINT, wintypes.LPCWSTR, wintypes.LPCVOID]
        shell32.SHChangeNotify.restype = None
        shell32.SHChangeNotify(SHCNE_DRIVEREMOVED, SHCNF_PATHW | SHCNF_FLUSH, drive_root, None)
    except Exception:
        pass


def _is_drive_letter_present(letter: str) -> bool:
    if platform.system() != "Windows" or not letter:
        return False
    ch = letter.strip().upper()[:1]
    if not ch or not ("A" <= ch <= "Z"):
        return False
    try:
        import ctypes

        mask = ctypes.windll.kernel32.GetLogicalDrives()
        return bool(mask & (1 << (ord(ch) - ord("A"))))
    except Exception:
        return os.path.exists(f"{ch}:\\")


def _is_local_port_open(port: int, timeout: float = 0.15) -> bool:
    if port <= 0 or port > 65535:
        return False
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=timeout):
            return True
    except OSError:
        return False


def _force_unmount_windows_drive(
    letter: str,
    remote_targets: Optional[List[str]] = None,
    port: int = 0,
) -> None:
    """
    Aggressively detaches a Windows WebDAV mapped drive using Win32 WNetCancelConnection2W(..., fForce=True)
    with net use /delete /y fallback, registry cleanup, and SHChangeNotify Explorer refresh so no ghost
    drive remains stuck in File Explorer even when Explorer holds open handles.
    """
    if platform.system() != "Windows":
        return

    clean = letter.strip().upper().rstrip("\\/")
    if len(clean) == 1 and clean.isalpha():
        clean = f"{clean}:"

    # 1. Native Win32 force-cancel (fForce=True succeeds even with open Explorer handles / error 2401)
    try:
        import ctypes
        from ctypes import wintypes

        mpr = ctypes.windll.mpr
        mpr.WNetCancelConnection2W.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.BOOL]
        mpr.WNetCancelConnection2W.restype = wintypes.DWORD
        CONNECT_UPDATE_PROFILE = 0x00000001
        NO_ERROR = 0
        ERROR_NOT_CONNECTED = 2250

        rc = mpr.WNetCancelConnection2W(clean, CONNECT_UPDATE_PROFILE, True) if clean else ERROR_NOT_CONNECTED
        if rc not in (NO_ERROR, ERROR_NOT_CONNECTED):
            # Retry without profile flag and also cancel by UNC/HTTP remote name
            mpr.WNetCancelConnection2W(clean, 0, True)
            for target in (remote_targets or []):
                if target:
                    mpr.WNetCancelConnection2W(target, CONNECT_UPDATE_PROFILE, True)
                    mpr.WNetCancelConnection2W(target, 0, True)
    except Exception:
        pass

    # 2. Fallback: net use /delete /y if the drive letter is still registered
    if clean:
        for attempt in range(2):
            if not _is_drive_letter_present(clean):
                break
            try:
                subprocess.run(
                    ["net", "use", clean, "/delete", "/y"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    creationflags=_CREATE_NO_WINDOW,
                    timeout=6,
                )
            except Exception:
                pass
            if _is_drive_letter_present(clean) and attempt == 0:
                time.sleep(0.25)

    # 3. Clean up MountPoints2 label and force Explorer UI refresh
    if port:
        _remove_windows_drive_label(port)
    if clean:
        _notify_explorer_drive_removed(clean)


_NET_USE_POCKETCLOUD_RE = re.compile(
    r"\b([A-Z]:)\s+(\\\\localhost@(\d+)\\DavWWWRoot|https?://(?:localhost|127\.0\.0\.1):(\d+)[^\s]*)",
    re.IGNORECASE,
)


def _parse_pocketcloud_net_use_entries(net_use_output: str) -> List[Tuple[str, str, int]]:
    """Parses `net use` output and returns [(drive_letter, remote_target, port)] for localhost WebDAV entries only."""
    found: List[Tuple[str, str, int]] = []
    seen: Set[Tuple[str, int]] = set()
    for line in (net_use_output or "").splitlines():
        m = _NET_USE_POCKETCLOUD_RE.search(line)
        if not m:
            continue
        letter = m.group(1).upper()
        remote = m.group(2)
        port_str = m.group(3) or m.group(4) or "0"
        try:
            port = int(port_str)
        except ValueError:
            continue
        if port <= 0 or (letter, port) in seen:
            continue
        seen.add((letter, port))
        found.append((letter, remote, port))
    return found


def cleanup_stale_pocketcloud_drives(exclude_ports: Optional[Set[int]] = None) -> List[str]:
    """
    Finds and force-unmounts any orphaned PocketCloud localhost WebDAV drive mappings left behind
    by an unclean disconnect, network drop, sleep, or app crash — without touching any other drives.
    """
    if platform.system() != "Windows":
        return []
    active_ports = exclude_ports or set()
    removed: List[str] = []

    try:
        proc = subprocess.run(
            ["net", "use"],
            capture_output=True,
            text=True,
            creationflags=_CREATE_NO_WINDOW,
            timeout=6,
        )
        entries = _parse_pocketcloud_net_use_entries(proc.stdout or "")
        for letter, remote, port in entries:
            if port in active_ports:
                continue
            if _is_local_port_open(port):
                continue
            _force_unmount_windows_drive(letter, [remote], port=port)
            removed.append(letter)
    except Exception:
        pass

    # Sweep dead PocketCloud MountPoints2 registry labels left from crashed sessions
    try:
        import winreg  # type: ignore

        mp_path = r"Software\Microsoft\Windows\CurrentVersion\Explorer\MountPoints2"
        dead_keys: List[str] = []
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, mp_path, 0, winreg.KEY_READ) as mp_key:
            idx = 0
            while True:
                try:
                    sub_name = winreg.EnumKey(mp_key, idx)
                    idx += 1
                except OSError:
                    break
                m = re.fullmatch(r"##localhost@(\d+)#DavWWWRoot", sub_name, re.IGNORECASE)
                if not m:
                    continue
                port = int(m.group(1))
                if port in active_ports or _is_local_port_open(port):
                    continue
                try:
                    with winreg.OpenKey(mp_key, sub_name, 0, winreg.KEY_READ) as sk:
                        lbl, _ = winreg.QueryValueEx(sk, "_LabelFromReg")
                        if isinstance(lbl, str) and lbl.startswith("PocketCloud"):
                            dead_keys.append(sub_name)
                except OSError:
                    pass
        if dead_keys:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, mp_path, 0, winreg.KEY_ALL_ACCESS) as mp_key:
                for sub_name in dead_keys:
                    try:
                        winreg.DeleteKey(mp_key, sub_name)
                    except OSError:
                        pass
    except Exception:
        pass

    return removed


def _ensure_webclient_service_started() -> None:
    """Attempts to trigger/start the Windows WebClient service quietly if stopped."""
    if platform.system() != "Windows":
        return
    try:
        subprocess.run(
            ["sc", "start", "WebClient"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=_CREATE_NO_WINDOW,
            timeout=5,
        )
    except Exception:
        pass


# ---------------------------------------------------------------------------
# RFC 4918 WebDAV Bridge Server (127.0.0.1 loopback only)
# ---------------------------------------------------------------------------

def _fmt_http_date(epoch_ms: int) -> str:
    ts = (epoch_ms / 1000.0) if epoch_ms and epoch_ms > 0 else time.time()
    return email.utils.formatdate(ts, usegmt=True)


def _fmt_iso_date(epoch_ms: int) -> str:
    ts = (epoch_ms / 1000.0) if epoch_ms and epoch_ms > 0 else time.time()
    dt = datetime.datetime.fromtimestamp(ts, tz=datetime.timezone.utc)
    return dt.strftime("%Y-%m-%dT%H:%M:%SZ")


def _clean_rel_path(raw_url_path: str) -> str:
    path_only = raw_url_path.split("?", 1)[0]
    decoded = urllib.parse.unquote(path_only)
    # Strip Windows DavWWWRoot prefix if present
    parts = [p for p in decoded.replace("\\", "/").split("/") if p and p != "."]
    if parts and parts[0].lower() == "davwwwroot":
        parts = parts[1:]
    if any(p == ".." for p in parts):
        raise ValueError("Invalid path traversal")
    return "/".join(parts)


def _split_parent_name(rel_path: str) -> Tuple[str, str]:
    clean = rel_path.strip("/")
    if "/" not in clean:
        return "", clean
    parent, name = clean.rsplit("/", 1)
    return parent, name


def _extract_dav_prefix(raw_url_path: str) -> str:
    path_only = raw_url_path.split("?", 1)[0]
    parts = [p for p in urllib.parse.unquote(path_only).replace("\\", "/").split("/") if p]
    if parts and parts[0].lower() == "davwwwroot":
        return f"/{parts[0]}"
    return ""


def _encode_href(rel_path: str, is_dir: bool, href_prefix: str = "") -> str:
    clean = rel_path.strip("/")
    prefix = href_prefix.rstrip("/")
    if not clean:
        return f"{prefix}/" if prefix else "/"
    quoted = urllib.parse.quote(clean, safe="/")
    base = f"{prefix}/{quoted}" if prefix else f"/{quoted}"
    return f"{base}/" if is_dir else base


def _make_etag(rel_path: str, size: int, last_modified: int) -> str:
    raw = f"{rel_path}|{size}|{last_modified}".encode("utf-8")
    return f'"{hashlib.sha256(raw).hexdigest()[:16]}"'


def _build_prop_response_xml(
    rel_path: str,
    item: Optional[CloudItem],
    is_root: bool = False,
    href_prefix: str = "",
) -> str:
    is_dir = True if is_root else bool(item.is_directory if item else False)
    href = _encode_href(rel_path, is_dir=is_dir, href_prefix=href_prefix)
    if is_root:
        display_name = "PocketCloud"
        size = 0
        last_mod = int(time.time() * 1000)
        mime = "httpd/unix-directory"
    else:
        assert item is not None
        display_name = item.name
        size = item.size
        last_mod = item.last_modified
        mime = item.mime_type or "application/octet-stream"

    escaped_name = saxutils.escape(display_name)
    etag = _make_etag(rel_path, size, last_mod)
    last_mod_str = _fmt_http_date(last_mod)
    created_str = _fmt_iso_date(last_mod)

    if is_dir:
        res_type = "<D:resourcetype><D:collection/></D:resourcetype>"
        extra_props = (
            f"<D:quota-available-bytes>{VIRTUAL_QUOTA_AVAILABLE_BYTES}</D:quota-available-bytes>"
            f"<D:quota-used-bytes>0</D:quota-used-bytes>"
        )
    else:
        res_type = "<D:resourcetype/>"
        extra_props = (
            f"<D:getcontentlength>{size}</D:getcontentlength>"
            f"<D:getcontenttype>{saxutils.escape(mime)}</D:getcontenttype>"
        )

    lock_support = (
        "<D:supportedlock>"
        "<D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry>"
        "</D:supportedlock>"
    )

    return (
        "<D:response>"
        f"<D:href>{saxutils.escape(href)}</D:href>"
        "<D:propstat>"
        "<D:prop>"
        f"<D:displayname>{escaped_name}</D:displayname>"
        f"{res_type}"
        f"<D:getlastmodified>{last_mod_str}</D:getlastmodified>"
        f"<D:creationdate>{created_str}</D:creationdate>"
        f"<D:getetag>{etag}</D:getetag>"
        f"{extra_props}"
        f"{lock_support}"
        "</D:prop>"
        "<D:status>HTTP/1.1 200 OK</D:status>"
        "</D:propstat>"
        "</D:response>"
    )


class _LimitedBodyIterator:
    """Streams exact Content-Length bytes from rfile in 64 KB chunks without buffering into RAM."""

    def __init__(self, rfile, length: int):
        self._rfile = rfile
        self._remaining = length
        self._length = length

    def __len__(self) -> int:
        return self._length

    def read(self, size: int = 65536) -> bytes:
        if self._remaining <= 0:
            return b""
        to_read = min(self._remaining, size if size and size > 0 else 65536)
        chunk = self._rfile.read(to_read)
        if not chunk:
            self._remaining = 0
            return b""
        self._remaining -= len(chunk)
        return chunk


def _iter_chunked_request_body(rfile) -> Iterator[bytes]:
    """Streams HTTP/1.1 Transfer-Encoding: chunked request bodies directly without RAM buffering."""
    while True:
        size_line = rfile.readline(8192)
        if not size_line:
            break
        size_str = size_line.strip().split(b";", 1)[0]
        if not size_str:
            continue
        chunk_len = int(size_str, 16)
        if chunk_len == 0:
            while True:
                trailer = rfile.readline(8192)
                if not trailer or trailer in (b"\r\n", b"\n"):
                    break
            break
        rem = chunk_len
        while rem > 0:
            piece = rfile.read(min(65536, rem))
            if not piece:
                return
            yield piece
            rem -= len(piece)
        rfile.readline(8192)  # trailing CRLF


class _ThreadingWebDavHttpServer(http.server.ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True


class LocalWebDavServer:
    """
    Loopback-only RFC 4918 WebDAV server translating Windows File Explorer operations
    into streaming PocketCloud API calls.
    """

    DIR_CACHE_TTL_SEC = 2.5

    def __init__(
        self,
        api_client: CloudApiClient,
        allow_write: bool = True,
        on_activity: Optional[Callable[[str], None]] = None,
    ):
        self.api_client = api_client
        self.allow_write = allow_write
        self.on_activity = on_activity

        self.port: int = 0
        self._httpd: Optional[_ThreadingWebDavHttpServer] = None
        self._thread: Optional[threading.Thread] = None

        self._cache_lock = threading.Lock()
        self._dir_cache: Dict[str, Tuple[float, List[CloudItem]]] = {}
        self._locks_lock = threading.Lock()
        self._locks: Dict[str, str] = {}  # token -> rel_path

    def start(self) -> int:
        parent = self

        class _DavHandler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, _format: str, *args) -> None:
                return

            def _send_simple(self, code: int, body: bytes = b"", headers: Optional[Dict[str, str]] = None) -> None:
                self.send_response(code)
                has_cl = False
                if headers:
                    for k, v in headers.items():
                        if k.lower() == "content-length":
                            has_cl = True
                        self.send_header(k, v)
                if not has_cl:
                    self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if body and self.command != "HEAD":
                    self.wfile.write(body)

            def _read_and_discard_body(self) -> None:
                te = (self.headers.get("Transfer-Encoding") or "").lower()
                if "chunked" in te:
                    for _ in _iter_chunked_request_body(self.rfile):
                        pass
                    return
                try:
                    cl = int(self.headers.get("Content-Length") or "0")
                except ValueError:
                    cl = 0
                if cl > 0:
                    rem = cl
                    while rem > 0:
                        chunk = self.rfile.read(min(65536, rem))
                        if not chunk:
                            break
                        rem -= len(chunk)

            def do_OPTIONS(self) -> None:
                self._send_simple(
                    200,
                    b"",
                    {
                        "DAV": "1, 2",
                        "MS-Author-Via": "DAV",
                        "Allow": "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, PROPPATCH, MKCOL, MOVE, COPY, LOCK, UNLOCK",
                        "Accept-Ranges": "bytes",
                    },
                )

            def do_PROPFIND(self) -> None:
                self._read_and_discard_body()
                try:
                    rel = _clean_rel_path(self.path)
                except ValueError:
                    self._send_simple(400)
                    return

                href_prefix = _extract_dav_prefix(self.path)
                depth_raw = (self.headers.get("Depth") or "1").strip().lower()
                depth = 0 if depth_raw == "0" else 1

                try:
                    responses_xml: List[str] = []
                    if not rel:
                        responses_xml.append(_build_prop_response_xml("", None, is_root=True, href_prefix=href_prefix))
                        if depth >= 1:
                            children = parent.get_dir_listing("")
                            for child in children:
                                responses_xml.append(
                                    _build_prop_response_xml(child.path, child, is_root=False, href_prefix=href_prefix)
                                )
                    else:
                        item = parent.lookup_item(rel)
                        if item is None:
                            self._send_simple(404)
                            return
                        responses_xml.append(
                            _build_prop_response_xml(item.path, item, is_root=False, href_prefix=href_prefix)
                        )
                        if item.is_directory and depth >= 1:
                            children = parent.get_dir_listing(item.path)
                            for child in children:
                                responses_xml.append(
                                    _build_prop_response_xml(child.path, child, is_root=False, href_prefix=href_prefix)
                                )

                    xml_body = (
                        '<?xml version="1.0" encoding="utf-8"?>'
                        '<D:multistatus xmlns:D="DAV:">'
                        + "".join(responses_xml)
                        + "</D:multistatus>"
                    ).encode("utf-8")
                    self._send_simple(
                        207,
                        xml_body,
                        {"Content-Type": 'application/xml; charset="utf-8"'},
                    )
                except CloudApiError as exc:
                    self._send_simple(404 if exc.status_code == 404 else 502)
                except Exception:
                    self._send_simple(502)

            def do_PROPPATCH(self) -> None:
                # Windows Explorer sends PROPPATCH to set Win32LastModifiedTime/Win32FileAttributes after PUT
                self._read_and_discard_body()
                try:
                    rel = _clean_rel_path(self.path)
                except ValueError:
                    self._send_simple(400)
                    return
                href_prefix = _extract_dav_prefix(self.path)
                href = _encode_href(rel, is_dir=False, href_prefix=href_prefix)
                xml_body = (
                    '<?xml version="1.0" encoding="utf-8"?>'
                    '<D:multistatus xmlns:D="DAV:">'
                    "<D:response>"
                    f"<D:href>{saxutils.escape(href)}</D:href>"
                    "<D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat>"
                    "</D:response>"
                    "</D:multistatus>"
                ).encode("utf-8")
                self._send_simple(207, xml_body, {"Content-Type": 'application/xml; charset="utf-8"'})

            def do_LOCK(self) -> None:
                self._read_and_discard_body()
                if not parent.allow_write:
                    self._send_simple(403)
                    return
                try:
                    rel = _clean_rel_path(self.path)
                except ValueError:
                    self._send_simple(400)
                    return
                token = f"opaquelocktoken:{uuid.uuid4()}"
                with parent._locks_lock:
                    parent._locks[token] = rel
                href_prefix = _extract_dav_prefix(self.path)
                href = _encode_href(rel, is_dir=False, href_prefix=href_prefix)
                xml_body = (
                    '<?xml version="1.0" encoding="utf-8"?>'
                    '<D:prop xmlns:D="DAV:"><D:lockdiscovery><D:activelock>'
                    "<D:locktype><D:write/></D:locktype>"
                    "<D:lockscope><D:exclusive/></D:lockscope>"
                    "<D:depth>0</D:depth>"
                    "<D:owner><D:href>PocketCloud</D:href></D:owner>"
                    "<D:timeout>Second-3600</D:timeout>"
                    f"<D:locktoken><D:href>{token}</D:href></D:locktoken>"
                    f"<D:lockroot><D:href>{saxutils.escape(href)}</D:href></D:lockroot>"
                    "</D:activelock></D:lockdiscovery></D:prop>"
                ).encode("utf-8")
                self._send_simple(
                    200,
                    xml_body,
                    {
                        "Content-Type": 'application/xml; charset="utf-8"',
                        "Lock-Token": f"<{token}>",
                    },
                )

            def do_UNLOCK(self) -> None:
                self._read_and_discard_body()
                raw_tok = (self.headers.get("Lock-Token") or "").strip().strip("<>")
                if raw_tok:
                    with parent._locks_lock:
                        parent._locks.pop(raw_tok, None)
                self._send_simple(204)

            def do_HEAD(self) -> None:
                self._handle_get_or_head(is_head=True)

            def do_GET(self) -> None:
                self._handle_get_or_head(is_head=False)

            def _handle_get_or_head(self, is_head: bool) -> None:
                try:
                    rel = _clean_rel_path(self.path)
                except ValueError:
                    self._send_simple(400)
                    return
                if not rel:
                    self._send_simple(200, b"", {"Content-Type": "text/plain"})
                    return

                item = parent.lookup_item(rel)
                if item is None:
                    self._send_simple(404)
                    return
                if item.is_directory:
                    self._send_simple(200, b"", {"Content-Type": "httpd/unix-directory"})
                    return

                if is_head:
                    self._send_simple(
                        200,
                        b"",
                        {
                            "Content-Type": item.mime_type or "application/octet-stream",
                            "Content-Length": str(item.size),
                            "Last-Modified": _fmt_http_date(item.last_modified),
                            "ETag": _make_etag(item.path, item.size, item.last_modified),
                            "Accept-Ranges": "bytes",
                        },
                    )
                    return

                range_hdr = self.headers.get("Range")
                resp = None
                try:
                    resp = parent.api_client.open_download_stream(rel, range_header=range_hdr)
                    if resp.status_code not in (200, 206):
                        self._send_simple(404 if resp.status_code == 404 else 502)
                        return
                    self.send_response(resp.status_code)
                    self.send_header(
                        "Content-Type",
                        resp.headers.get("Content-Type") or item.mime_type or "application/octet-stream",
                    )
                    cl = resp.headers.get("Content-Length")
                    if cl is not None:
                        self.send_header("Content-Length", cl)
                    cr = resp.headers.get("Content-Range")
                    if cr:
                        self.send_header("Content-Range", cr)
                    self.send_header("Accept-Ranges", "bytes")
                    self.send_header("Last-Modified", _fmt_http_date(item.last_modified))
                    self.send_header("ETag", _make_etag(item.path, item.size, item.last_modified))
                    self.end_headers()
                    for chunk in resp.iter_content(chunk_size=65536):
                        if chunk:
                            self.wfile.write(chunk)
                    self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                    pass
                except Exception:
                    try:
                        self._send_simple(502)
                    except Exception:
                        pass
                finally:
                    if resp is not None:
                        try:
                            resp.close()
                        except Exception:
                            pass

            def do_PUT(self) -> None:
                if not parent.allow_write:
                    self._read_and_discard_body()
                    self._send_simple(403)
                    return
                try:
                    rel = _clean_rel_path(self.path)
                except ValueError:
                    self._read_and_discard_body()
                    self._send_simple(400)
                    return
                if not rel:
                    self._read_and_discard_body()
                    self._send_simple(400)
                    return

                if (self.headers.get("Expect") or "").lower() == "100-continue":
                    self.send_response_only(100, "Continue")
                    self.end_headers()

                parent_dir, file_name = _split_parent_name(rel)
                existed = parent.lookup_item(rel) is not None
                te = (self.headers.get("Transfer-Encoding") or "").lower()
                mime = self.headers.get("Content-Type")
                try:
                    if "chunked" in te:
                        parent.api_client.upload_stream(
                            parent_dir,
                            file_name,
                            _iter_chunked_request_body(self.rfile),
                            content_length=None,
                            mime_type=mime,
                        )
                    else:
                        try:
                            cl = int(self.headers.get("Content-Length") or "0")
                        except ValueError:
                            cl = 0
                        if cl <= 0:
                            parent.api_client.upload_stream(
                                parent_dir,
                                file_name,
                                b"",
                                content_length=0,
                                mime_type=mime,
                            )
                        else:
                            parent.api_client.upload_stream(
                                parent_dir,
                                file_name,
                                _LimitedBodyIterator(self.rfile, cl),
                                content_length=cl,
                                mime_type=mime,
                            )
                    parent.invalidate_cache(parent_dir)
                    if parent.on_activity:
                        parent.on_activity(f"บันทึกไฟล์ผ่านไดรฟ์: {file_name}")
                    self._send_simple(204 if existed else 201)
                except CloudApiError as exc:
                    self._send_simple(403 if exc.status_code == 403 else 500)
                except Exception:
                    self._send_simple(500)

            def do_MKCOL(self) -> None:
                self._read_and_discard_body()
                if not parent.allow_write:
                    self._send_simple(403)
                    return
                try:
                    rel = _clean_rel_path(self.path)
                except ValueError:
                    self._send_simple(400)
                    return
                if not rel:
                    self._send_simple(405)
                    return
                if parent.lookup_item(rel) is not None:
                    self._send_simple(405)
                    return
                parent_dir, name = _split_parent_name(rel)
                try:
                    parent.api_client.create_folder(parent_dir, name)
                    parent.invalidate_cache(parent_dir)
                    self._send_simple(201)
                except CloudApiError as exc:
                    self._send_simple(403 if exc.status_code == 403 else 409)
                except Exception:
                    self._send_simple(500)

            def do_DELETE(self) -> None:
                self._read_and_discard_body()
                if not parent.allow_write:
                    self._send_simple(403)
                    return
                try:
                    rel = _clean_rel_path(self.path)
                except ValueError:
                    self._send_simple(400)
                    return
                if not rel:
                    self._send_simple(403)
                    return
                parent_dir, _ = _split_parent_name(rel)
                try:
                    parent.api_client.delete_item(rel)
                    parent.invalidate_cache(parent_dir)
                    parent.invalidate_cache(rel)
                    self._send_simple(204)
                except CloudApiError as exc:
                    self._send_simple(404 if exc.status_code == 404 else 403)
                except Exception:
                    self._send_simple(500)

            def do_MOVE(self) -> None:
                self._handle_move_or_copy(is_copy=False)

            def do_COPY(self) -> None:
                self._handle_move_or_copy(is_copy=True)

            def _handle_move_or_copy(self, is_copy: bool) -> None:
                self._read_and_discard_body()
                if not parent.allow_write:
                    self._send_simple(403)
                    return
                dest_hdr = (self.headers.get("Destination") or "").strip()
                if not dest_hdr:
                    self._send_simple(400)
                    return
                try:
                    src_rel = _clean_rel_path(self.path)
                    parsed_dest = urllib.parse.urlparse(dest_hdr)
                    dst_rel = _clean_rel_path(parsed_dest.path)
                except ValueError:
                    self._send_simple(400)
                    return
                if not src_rel or not dst_rel or src_rel == dst_rel:
                    self._send_simple(403)
                    return

                overwrite = (self.headers.get("Overwrite") or "T").strip().upper() != "F"
                src_item = parent.lookup_item(src_rel)
                if src_item is None:
                    self._send_simple(404)
                    return
                dst_existing = parent.lookup_item(dst_rel)
                if dst_existing is not None and not overwrite:
                    self._send_simple(412)
                    return

                src_parent, _ = _split_parent_name(src_rel)
                dst_parent, dst_name = _split_parent_name(dst_rel)

                try:
                    # Fast-path: same folder rename
                    if not is_copy and src_parent == dst_parent:
                        if dst_existing is not None:
                            parent.api_client.delete_item(dst_rel)
                        parent.api_client.rename_item(src_rel, dst_name)
                        parent.invalidate_cache(src_parent)
                        parent.invalidate_cache(src_rel)
                        self._send_simple(204 if dst_existing is not None else 201)
                        return

                    # Cross-folder file or directory copy / move via streaming download -> upload
                    def _copy_file(f_src: str, f_dst_parent: str, f_dst_name: str, f_mime: Optional[str]) -> None:
                        resp = parent.api_client.open_download_stream(f_src)
                        try:
                            if resp.status_code != 200:
                                raise CloudApiError(resp.status_code, "Download stream failed")
                            cl_hdr = resp.headers.get("Content-Length")
                            cl_val = int(cl_hdr) if cl_hdr and cl_hdr.isdigit() else None
                            if cl_val is not None and cl_val > 0 and resp.raw is not None:
                                resp.raw.decode_content = True
                                body_src = _LimitedBodyIterator(resp.raw, cl_val)
                            elif cl_val == 0:
                                body_src = b""
                            else:
                                body_src = resp.iter_content(chunk_size=65536)
                            parent.api_client.upload_stream(
                                f_dst_parent,
                                f_dst_name,
                                body_src,
                                content_length=cl_val,
                                mime_type=f_mime,
                            )
                        finally:
                            resp.close()

                    def _copy_dir_recursive(d_src: str, d_dst_parent: str, d_dst_name: str) -> None:
                        d_dst_full = f"{d_dst_parent}/{d_dst_name}" if d_dst_parent else d_dst_name
                        try:
                            parent.api_client.create_folder(d_dst_parent, d_dst_name)
                        except CloudApiError as exc:
                            if exc.status_code != 409:
                                raise
                        for child in parent.get_dir_listing(d_src):
                            if child.is_directory:
                                _copy_dir_recursive(child.path, d_dst_full, child.name)
                            else:
                                _copy_file(child.path, d_dst_full, child.name, child.mime_type)

                    if src_item.is_directory:
                        # Prevent copying/moving a folder into itself
                        if dst_rel == src_rel or dst_rel.startswith(src_rel + "/"):
                            self._send_simple(403)
                            return
                        _copy_dir_recursive(src_rel, dst_parent, dst_name)
                    else:
                        _copy_file(src_rel, dst_parent, dst_name, src_item.mime_type)

                    if not is_copy:
                        parent.api_client.delete_item(src_rel)
                        parent.invalidate_cache(src_parent)
                        parent.invalidate_cache(src_rel)
                    parent.invalidate_cache(dst_parent)
                    parent.invalidate_cache(dst_rel)
                    self._send_simple(204 if dst_existing is not None else 201)
                except CloudApiError as exc:
                    self._send_simple(403 if exc.status_code == 403 else 409)
                except Exception:
                    self._send_simple(500)

        srv = _ThreadingWebDavHttpServer(("127.0.0.1", 0), _DavHandler)
        self._httpd = srv
        self.port = srv.server_address[1]
        self._thread = threading.Thread(target=srv.serve_forever, daemon=True)
        self._thread.start()
        return self.port

    def get_dir_listing(self, rel_dir: str) -> List[CloudItem]:
        clean = rel_dir.strip("/")
        now = time.monotonic()
        with self._cache_lock:
            cached = self._dir_cache.get(clean)
            if cached and (now - cached[0]) <= self.DIR_CACHE_TTL_SEC:
                return cached[1]
        items = self.api_client.list_files(clean)
        with self._cache_lock:
            if len(self._dir_cache) > 128:
                self._dir_cache.clear()
            self._dir_cache[clean] = (time.monotonic(), items)
        return items

    def lookup_item(self, rel_path: str) -> Optional[CloudItem]:
        clean = rel_path.strip("/")
        if not clean:
            return None
        parent_dir, target_name = _split_parent_name(clean)
        try:
            siblings = self.get_dir_listing(parent_dir)
        except Exception:
            return None
        for it in siblings:
            if it.name == target_name:
                return it
        # Case-insensitive fallback for Windows File Explorer
        low = target_name.lower()
        for it in siblings:
            if it.name.lower() == low:
                return it
        return None

    def invalidate_cache(self, rel_dir: Optional[str] = None) -> None:
        with self._cache_lock:
            if rel_dir is None:
                self._dir_cache.clear()
            else:
                clean = rel_dir.strip("/")
                self._dir_cache.pop(clean, None)
                prefix = f"{clean}/" if clean else ""
                if prefix:
                    for k in [k for k in self._dir_cache if k.startswith(prefix)]:
                        self._dir_cache.pop(k, None)

    def stop(self) -> None:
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
        self.invalidate_cache(None)


# ---------------------------------------------------------------------------
# Windows Drive Mounter (net use P: http://localhost:<port>/)
# ---------------------------------------------------------------------------

class WindowsDriveMounter:
    """Manages lifecycle of the local WebDAV bridge + Windows mapped network drive letter."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._mount_generation: int = 0
        self.webdav_server: Optional[LocalWebDavServer] = None
        self.mounted_drive: str = ""
        self.webdav_url: str = ""
        self._mounted_port: int = 0
        self._mounted_targets: List[str] = []
        atexit.register(self._atexit_unmount)

    def _atexit_unmount(self) -> None:
        try:
            self.unmount()
        except Exception:
            pass

    @property
    def is_mounted(self) -> bool:
        return bool(self.mounted_drive and self.webdav_server is not None)

    def mount(
        self,
        api_client: CloudApiClient,
        drive_letter: str,
        device_name: str = "PocketCloud",
        allow_write: bool = True,
        on_activity: Optional[Callable[[str], None]] = None,
    ) -> Tuple[bool, str]:
        self.unmount()
        with self._lock:
            self._mount_generation += 1
            my_gen = self._mount_generation

        clean_letter = drive_letter.strip().upper().rstrip("\\/")
        if len(clean_letter) == 1 and clean_letter.isalpha():
            clean_letter = f"{clean_letter}:"
        if len(clean_letter) != 2 or not clean_letter[0].isalpha() or clean_letter[1] != ":":
            return False, f"ตัวอักษรไดรฟ์ไม่ถูกต้อง: {drive_letter}"

        dav = LocalWebDavServer(api_client=api_client, allow_write=allow_write, on_activity=on_activity)
        port = dav.start()
        url_http = f"http://localhost:{port}/"
        url_unc = rf"\\localhost@{port}\DavWWWRoot"

        if platform.system() != "Windows":
            with self._lock:
                if self._mount_generation != my_gen:
                    dav.stop()
                    return False, "ยกเลิกการเมาท์เนื่องจากตัดการเชื่อมต่อแล้ว"
                self.webdav_server = dav
                self.mounted_drive = clean_letter
                self.webdav_url = url_http
                self._mounted_port = port
                self._mounted_targets = [url_unc, url_http]
            return True, f"WebDAV พร้อมใช้งานที่ {url_http} (Linux/macOS mode)"

        _ensure_webclient_service_started()
        # Sweep any orphaned PocketCloud drives and force-clear target letter first
        cleanup_stale_pocketcloud_drives(exclude_ports={port})
        if _is_drive_letter_present(clean_letter):
            _force_unmount_windows_drive(clean_letter)

        # Abort early if disconnect/unmount was triggered while preparing
        with self._lock:
            if self._mount_generation != my_gen:
                dav.stop()
                return False, "ยกเลิกการเมาท์เนื่องจากตัดการเชื่อมต่อแล้ว"

        last_err = ""
        mounted_ok = False
        used_target = ""
        for target in (url_unc, url_http):
            try:
                proc = subprocess.run(
                    ["net", "use", clean_letter, target, "/persistent:no"],
                    capture_output=True,
                    text=True,
                    creationflags=_CREATE_NO_WINDOW,
                    timeout=15,
                )
                if proc.returncode == 0:
                    mounted_ok = True
                    used_target = target
                    break
                last_err = (proc.stderr or proc.stdout or f"exit {proc.returncode}").strip()
            except Exception as exc:
                last_err = str(exc)

        if not mounted_ok:
            dav.stop()
            return False, f"เมาท์ไดรฟ์ {clean_letter} ไม่สำเร็จ ({last_err or 'ตรวจสอบบริการ WebClient บน Windows'})"

        # Race-condition guard: if unmount() happened while `net use` was running, immediately undo the mount!
        with self._lock:
            if self._mount_generation != my_gen:
                cancelled = True
            else:
                cancelled = False
                self.webdav_server = dav
                self.mounted_drive = clean_letter
                self.webdav_url = url_http
                self._mounted_port = port
                self._mounted_targets = [used_target, url_unc, url_http]

        if cancelled:
            _force_unmount_windows_drive(clean_letter, [used_target, url_unc, url_http], port=port)
            dav.stop()
            return False, "ยกเลิกการเมาท์เนื่องจากตัดการเชื่อมต่อแล้ว"

        _set_windows_drive_label(port, f"PocketCloud ({device_name})")
        return True, f"เมาท์ไดรฟ์ {clean_letter}\\ สำเร็จ! จัดการไฟล์ผ่าน File Explorer ได้เลย"

    def unmount(self) -> None:
        with self._lock:
            # Increment generation first so any in-flight mount() will self-cancel and clean up
            self._mount_generation += 1
            letter = self.mounted_drive
            dav = self.webdav_server
            port = self._mounted_port
            targets = list(self._mounted_targets)
            self.mounted_drive = ""
            self.webdav_url = ""
            self.webdav_server = None
            self._mounted_port = 0
            self._mounted_targets = []

        # Force-unmount BEFORE stopping LocalWebDavServer so WebClient detaches immediately (<200ms)
        if letter and platform.system() == "Windows":
            _force_unmount_windows_drive(letter, targets, port=port)

        if dav is not None:
            dav.stop()

        # Sweep any remaining dead localhost WebDAV mappings so no ghost drive ever persists
        if platform.system() == "Windows":
            cleanup_stale_pocketcloud_drives()

    def open_in_explorer(self) -> bool:
        if not self.mounted_drive:
            return False
        if platform.system() == "Windows":
            try:
                os.startfile(f"{self.mounted_drive}\\")  # type: ignore[attr-defined]
                return True
            except Exception:
                try:
                    subprocess.Popen(["explorer.exe", f"{self.mounted_drive}\\"], creationflags=_CREATE_NO_WINDOW)
                    return True
                except Exception:
                    return False
        return False
