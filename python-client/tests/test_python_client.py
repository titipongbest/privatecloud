import http.server
import json
import os
import socketserver
import sys
import tempfile
import threading
import unittest
import urllib.parse

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from pocketcloud_api import CloudApiClient, CloudApiError
from pocketcloud_protocol import (
    HEADER_TOKEN,
    decrypt_aes_gcm,
    derive_aes_key,
    encrypt_aes_gcm,
    format_cloud_code_display,
    format_file_size,
    is_likely_cloud_code,
    normalize_base_url,
    normalize_cloud_code,
    parse_connection_link,
    room_topic_hash,
    url_decode,
    wan_topic_hash,
)


class _MockPocketCloudHandler(http.server.BaseHTTPRequestHandler):
    root_dir = ""
    expected_pin = "654321"

    def log_message(self, format, *args):
        pass

    def _auth_ok(self) -> bool:
        tok = self.headers.get(HEADER_TOKEN, "")
        return tok == self.expected_pin or url_decode(tok) == self.expected_pin

    def _send_json(self, code: int, obj: dict) -> None:
        raw = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        parsed = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
        if parsed.path == "/api/ping":
            self._send_json(200, {"ok": True, "app": "PocketCloud", "deviceName": "PyTestHost"})
            return
        if not self._auth_ok():
            self._send_json(401, {"ok": False, "message": "PIN ไม่ถูกต้อง"})
            return
        if parsed.path == "/api/info":
            self._send_json(
                200,
                {
                    "deviceName": "PyTestHost",
                    "rootFolderName": "TestRoot",
                    "allowWrite": True,
                },
            )
            return
        if parsed.path == "/api/files":
            rel = (qs.get("path") or [""])[0]
            target = os.path.join(self.root_dir, rel) if rel else self.root_dir
            items = []
            for entry in sorted(os.listdir(target)):
                full = os.path.join(target, entry)
                is_dir = os.path.isdir(full)
                items.append(
                    {
                        "name": entry,
                        "path": f"{rel}/{entry}" if rel else entry,
                        "isDirectory": is_dir,
                        "size": 0 if is_dir else os.path.getsize(full),
                        "lastModified": int(os.path.getmtime(full) * 1000),
                        "mimeType": "inode/directory" if is_dir else "application/octet-stream",
                    }
                )
            self._send_json(200, {"path": rel, "items": items})
            return
        if parsed.path == "/api/download":
            rel = (qs.get("path") or [""])[0]
            full = os.path.join(self.root_dir, rel)
            with open(full, "rb") as f:
                data = f.read()
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        self._send_json(404, {"ok": False, "message": "Not found"})

    def do_POST(self):
        parsed = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
        if not self._auth_ok():
            self._send_json(401, {"ok": False, "message": "PIN ไม่ถูกต้อง"})
            return
        if parsed.path == "/api/mkdir":
            parent = (qs.get("path") or [""])[0]
            name = (qs.get("name") or [""])[0]
            full = os.path.join(self.root_dir, parent, name) if parent else os.path.join(self.root_dir, name)
            os.makedirs(full, exist_ok=True)
            rel = f"{parent}/{name}" if parent else name
            self._send_json(
                201,
                {"name": name, "path": rel, "isDirectory": True, "size": 0, "lastModified": 0, "mimeType": "inode/directory"},
            )
            return
        if parsed.path == "/api/upload":
            parent = (qs.get("path") or [""])[0]
            name = (qs.get("name") or [""])[0]
            length = int(self.headers.get("Content-Length", "0"))
            body = self.rfile.read(length)
            full = os.path.join(self.root_dir, parent, name) if parent else os.path.join(self.root_dir, name)
            with open(full, "wb") as f:
                f.write(body)
            rel = f"{parent}/{name}" if parent else name
            self._send_json(
                201,
                {"name": name, "path": rel, "isDirectory": False, "size": len(body), "lastModified": 0, "mimeType": "application/octet-stream"},
            )
            return

    def do_DELETE(self):
        parsed = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
        if not self._auth_ok():
            self._send_json(401, {"ok": False, "message": "PIN ไม่ถูกต้อง"})
            return
        if parsed.path == "/api/file":
            rel = (qs.get("path") or [""])[0]
            full = os.path.join(self.root_dir, rel)
            if os.path.isfile(full):
                os.remove(full)
            elif os.path.isdir(full):
                os.rmdir(full)
            self._send_json(200, {"ok": True, "message": "deleted"})


class PocketCloudPythonClientTest(unittest.TestCase):
    def test_crypto_and_protocol_helpers(self):
        self.assertEqual(normalize_cloud_code("cloud://k7m-9p2"), "K7M9P2")
        self.assertEqual(format_cloud_code_display("k7m9p2"), "K7M-9P2")
        self.assertTrue(is_likely_cloud_code("K7M-9P2"))
        self.assertFalse(is_likely_cloud_code("http://192.168.1.42:8080"))
        self.assertEqual(normalize_base_url("192.168.1.42"), "http://192.168.1.42:8080")
        self.assertEqual(format_file_size(1536), "1.5 KB")
        self.assertEqual(len(room_topic_hash("K7M9P2")), 32)
        self.assertEqual(len(wan_topic_hash("203.0.113.5")), 24)

        key = derive_aes_key("K7M-9P2", "758687")
        self.assertEqual(len(key), 32)
        payload = b"Thai UTF-8 \xe0\xb8\x97\xe0\xb8\x94\xe0\xb8\xaa\xe0\xb8\xad\xe0\xb8\x9a AES-256-GCM"
        enc = encrypt_aes_gcm(key, payload)
        self.assertEqual(decrypt_aes_gcm(key, enc), payload)

        link = "pocketcloud://connect?url=http%3A%2F%2F192.168.1.50%3A8080&pin=758687&name=Pixel&cid=7P43ZD"
        parsed = parse_connection_link(link)
        self.assertIsNotNone(parsed)
        self.assertEqual(parsed.url, "http://192.168.1.50:8080")
        self.assertEqual(parsed.pin, "758687")
        self.assertEqual(parsed.cloud_id, "7P43ZD")

    def test_api_client_full_lifecycle(self):
        with tempfile.TemporaryDirectory() as tmp:
            _MockPocketCloudHandler.root_dir = tmp
            httpd = socketserver.TCPServer(("127.0.0.1", 0), _MockPocketCloudHandler)
            port = httpd.server_address[1]
            t = threading.Thread(target=httpd.serve_forever, daemon=True)
            t.start()
            try:
                bad_client = CloudApiClient(f"http://127.0.0.1:{port}", "000000")
                with self.assertRaises(CloudApiError) as ctx:
                    bad_client.get_server_info()
                self.assertEqual(ctx.exception.status_code, 401)
                bad_client.close()

                client = CloudApiClient(f"http://127.0.0.1:{port}", "654321")
                info = client.get_server_info()
                self.assertEqual(info.device_name, "PyTestHost")
                self.assertTrue(info.allow_write)

                client.create_folder("", "Docs")

                src_file = os.path.join(tmp, "_upload_src.bin")
                expected_bytes = bytes((i * 11) % 256 for i in range(180_000))
                with open(src_file, "wb") as f:
                    f.write(expected_bytes)

                uploaded = client.upload_file("Docs", src_file)
                self.assertEqual(uploaded.size, len(expected_bytes))

                items = client.list_files("Docs")
                self.assertEqual(len(items), 1)
                self.assertEqual(items[0].name, "_upload_src.bin")

                dl_path = os.path.join(tmp, "_downloaded.bin")
                client.download_file("Docs/_upload_src.bin", dl_path)
                with open(dl_path, "rb") as f:
                    self.assertEqual(f.read(), expected_bytes)

                client.delete_item("Docs/_upload_src.bin")
                self.assertEqual(len(client.list_files("Docs")), 0)
                client.close()
            finally:
                httpd.shutdown()
                httpd.server_close()


if __name__ == "__main__":
    unittest.main()
