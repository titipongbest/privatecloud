"""
PocketCloud HTTP API Client for Windows / Desktop Python app.
Supports streaming downloads & uploads without loading large files into RAM.
"""
from __future__ import annotations

import mimetypes
import os
import time
from dataclasses import dataclass
from typing import Callable, List, Optional

import requests

from pocketcloud_protocol import (
    HEADER_TOKEN,
    build_tls_session,
    normalize_base_url,
    normalize_fingerprint,
    url_encode,
)


class CloudApiError(Exception):
    def __init__(self, message: str, status_code: int = 0):
        super().__init__(message)
        self.status_code = status_code


@dataclass
class ServerInfo:
    device_name: str
    root_folder_name: str
    allow_write: bool
    version: str = "1.4"
    started_at: int = 0
    tls_cert_sha256: str = ""


@dataclass
class CloudItem:
    name: str
    path: str
    is_directory: bool
    size: int
    last_modified: int
    mime_type: str


class _ProgressFileReader:
    """File-like wrapper that streams chunks and invokes progress callback."""

    def __init__(
        self,
        file_obj,
        total_size: int,
        on_progress: Optional[Callable[[int, int], None]] = None,
    ):
        self._f = file_obj
        self._total = total_size
        self._sent = 0
        self._last_cb = 0.0
        self._on_progress = on_progress

    def __len__(self) -> int:
        return self._total

    def read(self, size: int = 65536) -> bytes:
        chunk = self._f.read(size if size and size > 0 else 65536)
        if chunk:
            self._sent += len(chunk)
            if self._on_progress:
                now = time.monotonic()
                if now - self._last_cb >= 0.1 or self._sent >= self._total:
                    self._last_cb = now
                    self._on_progress(self._sent, self._total)
        return chunk


class CloudApiClient:
    def __init__(
        self,
        base_url: str,
        access_pin: str,
        timeout: float = 15.0,
        expected_tls_cert_sha256: str = "",
    ):
        self.base_url = normalize_base_url(base_url)
        self.access_pin = access_pin.strip()
        self.timeout = timeout
        self.expected_tls_cert_sha256 = normalize_fingerprint(expected_tls_cert_sha256)
        self._session = build_tls_session(
            self.base_url,
            expected_sha256=self.expected_tls_cert_sha256,
            allow_tofu_for_private=True,
        )

    def _headers(self, extra: Optional[dict] = None) -> dict:
        hdrs = {}
        if self.access_pin:
            hdrs[HEADER_TOKEN] = url_encode(self.access_pin)
        if extra:
            hdrs.update(extra)
        return hdrs

    @staticmethod
    def _raise_for_error(resp: requests.Response) -> None:
        if resp.ok:
            return
        msg = None
        try:
            data = resp.json()
            msg = data.get("message")
        except Exception:
            pass
        if not msg:
            if resp.status_code == 401:
                msg = "รหัส PIN ไม่ถูกต้อง"
            elif resp.status_code == 403:
                msg = "เซิร์ฟเวอร์เปิดโหมดอ่านอย่างเดียว"
            elif resp.status_code == 404:
                msg = "ไม่พบไฟล์หรือโฟลเดอร์"
            elif resp.status_code == 429:
                msg = "ลองรหัส PIN ผิดหลายครั้ง กรุณารอสักครู่แล้วลองใหม่"
            elif resp.status_code in (502, 503, 504):
                msg = "เครื่องเซิร์ฟเวอร์ออฟไลน์หรือไม่ตอบสนอง"
            else:
                msg = f"เกิดข้อผิดพลาดจากเซิร์ฟเวอร์ (HTTP {resp.status_code})"
        raise CloudApiError(msg, resp.status_code)

    def ping(self, timeout: float = 5.0) -> bool:
        try:
            resp = self._session.get(
                f"{self.base_url}/api/ping",
                headers=self._headers(),
                timeout=(min(timeout, self.timeout), timeout),
            )
            ok = resp.status_code == 200
            resp.close()
            return ok
        except Exception:
            return False

    def get_server_info(self) -> ServerInfo:
        resp = self._session.get(
            f"{self.base_url}/api/info",
            headers=self._headers(),
            timeout=self.timeout,
        )
        self._raise_for_error(resp)
        d = resp.json()
        return ServerInfo(
            device_name=d.get("deviceName", "PocketCloud"),
            root_folder_name=d.get("rootFolderName", "Shared Folder"),
            allow_write=bool(d.get("allowWrite", False)),
            version=d.get("version", "1.4"),
            started_at=int(d.get("startedAt", 0)),
            tls_cert_sha256=normalize_fingerprint(d.get("tlsCertSha256", "")),
        )

    def list_files(self, relative_path: str = "") -> List[CloudItem]:
        resp = self._session.get(
            f"{self.base_url}/api/files?path={url_encode(relative_path)}",
            headers=self._headers(),
            timeout=self.timeout,
        )
        self._raise_for_error(resp)
        data = resp.json()
        items: List[CloudItem] = []
        for it in data.get("items", []):
            items.append(
                CloudItem(
                    name=it.get("name", ""),
                    path=it.get("path", ""),
                    is_directory=bool(it.get("isDirectory", False)),
                    size=int(it.get("size", 0)),
                    last_modified=int(it.get("lastModified", 0)),
                    mime_type=it.get("mimeType", "application/octet-stream"),
                )
            )
        return items

    def fetch_thumbnail(self, relative_path: str, size: int = 800) -> Optional[bytes]:
        try:
            resp = self._session.get(
                f"{self.base_url}/api/thumbnail?path={url_encode(relative_path)}&size={size}",
                headers=self._headers(),
                timeout=self.timeout,
            )
            if resp.status_code == 200:
                return resp.content
        except Exception:
            pass
        return None

    def fetch_text_preview(self, relative_path: str, max_bytes: int = 128 * 1024) -> str:
        resp = self._session.get(
            f"{self.base_url}/api/download?path={url_encode(relative_path)}",
            headers=self._headers({"Range": f"bytes=0-{max_bytes - 1}"}),
            timeout=self.timeout,
            stream=True,
        )
        if resp.status_code not in (200, 206):
            self._raise_for_error(resp)
        chunks = bytearray()
        for chunk in resp.iter_content(chunk_size=16384):
            if not chunk:
                continue
            rem = max_bytes - len(chunks)
            if rem <= 0:
                break
            chunks.extend(chunk[:rem])
        resp.close()
        return chunks.decode("utf-8", errors="replace")

    def download_file(
        self,
        relative_path: str,
        dest_path: str,
        on_progress: Optional[Callable[[int, int], None]] = None,
    ) -> str:
        resp = self._session.get(
            f"{self.base_url}/api/download?path={url_encode(relative_path)}",
            headers=self._headers(),
            timeout=(self.timeout, 120.0),
            stream=True,
        )
        self._raise_for_error(resp)
        total = int(resp.headers.get("Content-Length", "0") or "0")
        downloaded = 0
        last_cb = 0.0
        os.makedirs(os.path.dirname(os.path.abspath(dest_path)), exist_ok=True)
        try:
            with open(dest_path, "wb") as out:
                for chunk in resp.iter_content(chunk_size=65536):
                    if not chunk:
                        continue
                    out.write(chunk)
                    downloaded += len(chunk)
                    if on_progress:
                        now = time.monotonic()
                        if now - last_cb >= 0.1:
                            last_cb = now
                            on_progress(downloaded, total)
            if on_progress:
                on_progress(downloaded, total or downloaded)
            return dest_path
        except Exception:
            if os.path.exists(dest_path):
                try:
                    os.remove(dest_path)
                except OSError:
                    pass
            raise
        finally:
            resp.close()

    def upload_file(
        self,
        parent_path: str,
        local_file_path: str,
        on_progress: Optional[Callable[[int, int], None]] = None,
    ) -> CloudItem:
        file_name = os.path.basename(local_file_path)
        file_size = os.path.getsize(local_file_path)
        mime, _ = mimetypes.guess_type(file_name)
        mime = mime or "application/octet-stream"

        with open(local_file_path, "rb") as f:
            reader = _ProgressFileReader(f, file_size, on_progress)
            resp = self._session.post(
                f"{self.base_url}/api/upload?path={url_encode(parent_path)}&name={url_encode(file_name)}",
                headers=self._headers(
                    {
                        "Content-Type": mime,
                        "Content-Length": str(file_size),
                    }
                ),
                data=reader,
                timeout=(self.timeout, 300.0),
            )
        self._raise_for_error(resp)
        d = resp.json()
        return CloudItem(
            name=d.get("name", file_name),
            path=d.get("path", file_name),
            is_directory=bool(d.get("isDirectory", False)),
            size=int(d.get("size", file_size)),
            last_modified=int(d.get("lastModified", 0)),
            mime_type=d.get("mimeType", mime),
        )

    def create_folder(self, parent_path: str, name: str) -> CloudItem:
        resp = self._session.post(
            f"{self.base_url}/api/mkdir?path={url_encode(parent_path)}&name={url_encode(name)}",
            headers=self._headers(),
            timeout=self.timeout,
        )
        self._raise_for_error(resp)
        d = resp.json()
        return CloudItem(
            name=d.get("name", name),
            path=d.get("path", name),
            is_directory=True,
            size=0,
            last_modified=int(d.get("lastModified", 0)),
            mime_type="inode/directory",
        )

    def open_download_stream(
        self,
        relative_path: str,
        range_header: Optional[str] = None,
    ) -> requests.Response:
        extra = {"Range": range_header} if range_header else None
        return self._session.get(
            f"{self.base_url}/api/download?path={url_encode(relative_path)}",
            headers=self._headers(extra),
            timeout=(self.timeout, 3600.0),
            stream=True,
        )

    def head_download(self, relative_path: str) -> requests.Response:
        return self._session.head(
            f"{self.base_url}/api/download?path={url_encode(relative_path)}",
            headers=self._headers(),
            timeout=self.timeout,
        )

    def upload_stream(
        self,
        parent_path: str,
        file_name: str,
        data_source,
        content_length: Optional[int] = None,
        mime_type: Optional[str] = None,
    ) -> CloudItem:
        mime = mime_type or mimetypes.guess_type(file_name)[0] or "application/octet-stream"
        extra = {"Content-Type": mime}
        is_sized_source = isinstance(data_source, (bytes, bytearray)) or hasattr(data_source, "read")
        if is_sized_source and content_length is not None and content_length >= 0:
            extra["Content-Length"] = str(content_length)
        resp = self._session.post(
            f"{self.base_url}/api/upload?path={url_encode(parent_path)}&name={url_encode(file_name)}",
            headers=self._headers(extra),
            data=data_source,
            timeout=(self.timeout, 3600.0),
        )
        self._raise_for_error(resp)
        d = resp.json()
        return CloudItem(
            name=d.get("name", file_name),
            path=d.get("path", f"{parent_path}/{file_name}" if parent_path else file_name),
            is_directory=bool(d.get("isDirectory", False)),
            size=int(d.get("size", content_length or 0)),
            last_modified=int(d.get("lastModified", 0)),
            mime_type=d.get("mimeType", mime),
        )

    def rename_item(self, relative_path: str, new_name: str) -> CloudItem:
        resp = self._session.post(
            f"{self.base_url}/api/rename?path={url_encode(relative_path)}&name={url_encode(new_name)}",
            headers=self._headers(),
            timeout=self.timeout,
        )
        self._raise_for_error(resp)
        d = resp.json()
        return CloudItem(
            name=d.get("name", new_name),
            path=d.get("path", new_name),
            is_directory=bool(d.get("isDirectory", False)),
            size=int(d.get("size", 0)),
            last_modified=int(d.get("lastModified", 0)),
            mime_type=d.get("mimeType", "application/octet-stream"),
        )

    def delete_item(self, relative_path: str) -> None:
        resp = self._session.delete(
            f"{self.base_url}/api/file?path={url_encode(relative_path)}",
            headers=self._headers(),
            timeout=self.timeout,
        )
        self._raise_for_error(resp)

    def listen_server_events(
        self,
        stop_event,
        on_shutdown: Callable[[str], None],
    ) -> bool:
        """
        Subscribes to authenticated /api/events SSE stream on Direct HTTPS/LAN servers.
        Returns True when server_shutdown was received, False if endpoint unsupported (404/401/405).
        """
        import json as _json

        resp = self._session.get(
            f"{self.base_url}/api/events",
            headers=self._headers({"Accept": "text/event-stream"}),
            stream=True,
            timeout=(self.timeout, 40.0),
        )
        try:
            if resp.status_code in (401, 403, 404, 405):
                return False
            self._raise_for_error(resp)
            cur_event = ""
            for raw_line in resp.iter_lines(chunk_size=1, decode_unicode=True):
                if stop_event.is_set():
                    return False
                if raw_line is None:
                    continue
                line = raw_line.strip()
                if not line:
                    cur_event = ""
                    continue
                if line.startswith("event:"):
                    cur_event = line.split(":", 1)[1].strip()
                elif line.startswith("data:"):
                    payload_str = line.split(":", 1)[1].strip()
                    msg_type = ""
                    msg_text = ""
                    try:
                        parsed = _json.loads(payload_str)
                        msg_type = str(parsed.get("type") or "")
                        msg_text = str(parsed.get("message") or "")
                    except Exception:
                        pass
                    if msg_type == "server_shutdown" or cur_event == "shutdown":
                        on_shutdown(msg_text or "เซิร์ฟเวอร์ปิดการทำงานแล้ว")
                        return True
            return False
        finally:
            try:
                resp.close()
            except Exception:
                pass

    def close(self) -> None:
        self._session.close()
