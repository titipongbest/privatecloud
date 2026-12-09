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
    derive_ecdh_session_key,
    encrypt_aes_gcm,
    format_cloud_code_display,
    format_file_size,
    generate_ecdh_keypair,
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
            if not os.path.isfile(full):
                self._send_json(404, {"ok": False, "message": "Not found"})
                return
            with open(full, "rb") as f:
                data = f.read()
            range_hdr = self.headers.get("Range")
            if range_hdr and range_hdr.startswith("bytes="):
                spec = range_hdr[6:].split(",", 1)[0].strip()
                s_str, e_str = spec.split("-", 1)
                start = int(s_str) if s_str else 0
                end = int(e_str) if e_str else len(data) - 1
                end = min(end, len(data) - 1)
                part = data[start : end + 1]
                self.send_response(206)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(data)}")
                self.send_header("Content-Length", str(len(part)))
                self.end_headers()
                self.wfile.write(part)
                return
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
            te = (self.headers.get("Transfer-Encoding") or "").lower()
            if "chunked" in te:
                buf = bytearray()
                while True:
                    line = self.rfile.readline(8192).strip()
                    if not line:
                        continue
                    sz = int(line.split(b";", 1)[0], 16)
                    if sz == 0:
                        self.rfile.readline(8192)
                        break
                    buf.extend(self.rfile.read(sz))
                    self.rfile.readline(8192)
                body = bytes(buf)
            else:
                length = int(self.headers.get("Content-Length", "0"))
                body = self.rfile.read(length)
            full = os.path.join(self.root_dir, parent, name) if parent else os.path.join(self.root_dir, name)
            os.makedirs(os.path.dirname(full), exist_ok=True)
            with open(full, "wb") as f:
                f.write(body)
            rel = f"{parent}/{name}" if parent else name
            self._send_json(
                201,
                {"name": name, "path": rel, "isDirectory": False, "size": len(body), "lastModified": 0, "mimeType": "application/octet-stream"},
            )
            return
        if parsed.path == "/api/rename":
            rel = (qs.get("path") or [""])[0]
            new_name = (qs.get("name") or [""])[0]
            src_full = os.path.join(self.root_dir, rel)
            parent = os.path.dirname(rel)
            dst_rel = f"{parent}/{new_name}" if parent else new_name
            dst_full = os.path.join(self.root_dir, dst_rel)
            os.rename(src_full, dst_full)
            is_dir = os.path.isdir(dst_full)
            self._send_json(
                200,
                {
                    "name": new_name,
                    "path": dst_rel,
                    "isDirectory": is_dir,
                    "size": 0 if is_dir else os.path.getsize(dst_full),
                    "lastModified": int(os.path.getmtime(dst_full) * 1000),
                    "mimeType": "inode/directory" if is_dir else "application/octet-stream",
                },
            )
            return

    def do_DELETE(self):
        import shutil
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
                shutil.rmtree(full)
            self._send_json(200, {"ok": True, "message": "deleted"})


class PocketCloudPythonClientTest(unittest.TestCase):
    def test_crypto_and_protocol_helpers(self):
        self.assertEqual(normalize_cloud_code("cloud://k7m-9p2"), "K7M9P2")
        self.assertEqual(format_cloud_code_display("k7m9p2"), "K7M-9P2")
        self.assertTrue(is_likely_cloud_code("K7M-9P2"))
        self.assertFalse(is_likely_cloud_code("https://192.168.1.42:8080"))
        self.assertEqual(normalize_base_url("192.168.1.42"), "https://192.168.1.42:8080")
        self.assertEqual(format_file_size(1536), "1.5 KB")
        self.assertEqual(len(room_topic_hash("K7M9P2")), 32)
        self.assertEqual(len(wan_topic_hash("203.0.113.5")), 24)

        key = derive_aes_key("K7M-9P2", "75868712")
        self.assertEqual(len(key), 32)
        payload = b"Thai UTF-8 \xe0\xb8\x97\xe0\xb8\x94\xe0\xb8\xaa\xe0\xb8\xad\xe0\xb8\x9a AES-256-GCM"
        enc = encrypt_aes_gcm(key, payload, b"pc/v1/s/abc/c2s")
        self.assertEqual(decrypt_aes_gcm(key, enc, b"pc/v1/s/abc/c2s"), payload)
        with self.assertRaises(Exception):
            decrypt_aes_gcm(key, enc, b"pc/v1/s/abc/s2c")

        # Ephemeral ECDH P-256 + HKDF-SHA256 PFS agreement
        c_priv, c_pub = generate_ecdh_keypair()
        s_priv, s_pub = generate_ecdh_keypair()
        k_client = derive_ecdh_session_key(c_priv, s_pub, key, "sess-1")
        k_server = derive_ecdh_session_key(s_priv, c_pub, key, "sess-1")
        self.assertEqual(k_client, k_server)
        self.assertNotEqual(k_client, derive_ecdh_session_key(c_priv, s_pub, key, "sess-2"))

        fp = "a1" * 32
        link = f"pocketcloud://connect?url=https%3A%2F%2F192.168.1.50%3A8080&pin=75868712&name=Pixel&cid=7P43ZD&fp={fp}"
        parsed = parse_connection_link(link)
        self.assertIsNotNone(parsed)
        self.assertEqual(parsed.url, "https://192.168.1.50:8080")
        self.assertEqual(parsed.pin, "75868712")
        self.assertEqual(parsed.cloud_id, "7P43ZD")
        self.assertEqual(parsed.tls_cert_sha256, fp)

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

    def test_https_certificate_pinning_and_mitm_rejection(self):
        import datetime
        import hashlib
        import ssl
        import requests
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.x509.oid import NameOID

        with tempfile.TemporaryDirectory() as tmp:
            key = ec.generate_private_key(ec.SECP256R1())
            subject = issuer = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "PocketCloud Test")])
            now = datetime.datetime.now(datetime.timezone.utc)
            cert = (
                x509.CertificateBuilder()
                .subject_name(subject)
                .issuer_name(issuer)
                .public_key(key.public_key())
                .serial_number(x509.random_serial_number())
                .not_valid_before(now - datetime.timedelta(days=1))
                .not_valid_after(now + datetime.timedelta(days=30))
                .sign(key, hashes.SHA256())
            )
            cert_der = cert.public_bytes(serialization.Encoding.DER)
            cert_fp = hashlib.sha256(cert_der).hexdigest().lower()

            cert_path = os.path.join(tmp, "cert.pem")
            key_path = os.path.join(tmp, "key.pem")
            with open(cert_path, "wb") as f:
                f.write(cert.public_bytes(serialization.Encoding.PEM))
            with open(key_path, "wb") as f:
                f.write(
                    key.private_bytes(
                        serialization.Encoding.PEM,
                        serialization.PrivateFormat.PKCS8,
                        serialization.NoEncryption(),
                    )
                )

            _MockPocketCloudHandler.root_dir = tmp
            httpd = socketserver.TCPServer(("127.0.0.1", 0), _MockPocketCloudHandler)
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(certfile=cert_path, keyfile=key_path)
            httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
            port = httpd.server_address[1]
            t = threading.Thread(target=httpd.serve_forever, daemon=True)
            t.start()
            try:
                # 1. Exact SHA-256 pin succeeds
                pinned = CloudApiClient(f"https://127.0.0.1:{port}", "654321", expected_tls_cert_sha256=cert_fp)
                info = pinned.get_server_info()
                self.assertEqual(info.device_name, "PyTestHost")
                pinned.close()

                # 2. Wrong SHA-256 pin (simulated MITM) MUST fail with SSLError
                mitm = CloudApiClient(f"https://127.0.0.1:{port}", "654321", expected_tls_cert_sha256="0" * 64)
                with self.assertRaises(requests.exceptions.SSLError):
                    mitm.get_server_info()
                mitm.close()
            finally:
                httpd.shutdown()
                httpd.server_close()

    def test_webdav_virtual_drive_full_e2e(self):
        import http.client
        import xml.etree.ElementTree as ET
        import requests
        from pocketcloud_webdav import (
            LocalWebDavServer,
            WindowsDriveMounter,
            list_available_drive_letters,
        )

        self.assertTrue(len(list_available_drive_letters()) > 0)

        with tempfile.TemporaryDirectory() as tmp:
            _MockPocketCloudHandler.root_dir = tmp
            httpd = socketserver.ThreadingTCPServer(("127.0.0.1", 0), _MockPocketCloudHandler)
            api_port = httpd.server_address[1]
            t = threading.Thread(target=httpd.serve_forever, daemon=True)
            t.start()

            client = CloudApiClient(f"http://127.0.0.1:{api_port}", "654321")
            dav = LocalWebDavServer(client, allow_write=True)
            dav_port = dav.start()
            base = f"http://127.0.0.1:{dav_port}"

            try:
                # 1. OPTIONS
                r = requests.request("OPTIONS", f"{base}/")
                self.assertEqual(r.status_code, 200)
                self.assertIn("2", r.headers.get("DAV", ""))
                self.assertEqual(r.headers.get("MS-Author-Via"), "DAV")

                # 2. MKCOL (Thai folder name + second folder)
                thai_dir = urllib.parse.quote("งานเอกสาร")
                r = requests.request("MKCOL", f"{base}/{thai_dir}")
                self.assertEqual(r.status_code, 201)
                r = requests.request("MKCOL", f"{base}/Archive")
                self.assertEqual(r.status_code, 201)

                # 3. PUT 0-byte create (Explorer style) then overwrite with binary payload
                payload = bytes((i * 37) % 256 for i in range(150_000))
                file_url = f"{base}/{thai_dir}/manual.pdf"
                r = requests.put(file_url, data=b"")
                self.assertEqual(r.status_code, 201)
                r = requests.put(file_url, data=payload, headers={"Content-Type": "application/pdf"})
                self.assertEqual(r.status_code, 204)

                # 4. PUT with Transfer-Encoding: chunked (raw HTTP/1.1)
                chunk_payload = b"Hello Chunked WebDAV 4GB Stream!"
                conn = http.client.HTTPConnection("127.0.0.1", dav_port, timeout=10)
                conn.putrequest("PUT", f"/{thai_dir}/chunked.txt")
                conn.putheader("Transfer-Encoding", "chunked")
                conn.putheader("Content-Type", "text/plain")
                conn.endheaders()
                conn.send(f"{len(chunk_payload):x}\r\n".encode("ascii") + chunk_payload + b"\r\n0\r\n\r\n")
                resp = conn.getresponse()
                resp.read()
                self.assertEqual(resp.status, 201)
                conn.close()

                # 5. LOCK -> PROPPATCH -> UNLOCK (Adobe / Office save workflow)
                r = requests.request("LOCK", file_url)
                self.assertEqual(r.status_code, 200)
                lock_tok = r.headers.get("Lock-Token", "")
                self.assertTrue(lock_tok.startswith("<opaquelocktoken:"))
                r = requests.request("PROPPATCH", file_url, data=b"<D:propertyupdate xmlns:D='DAV:'/>")
                self.assertEqual(r.status_code, 207)
                r = requests.request("UNLOCK", file_url, headers={"Lock-Token": lock_tok})
                self.assertEqual(r.status_code, 204)

                # 6. PROPFIND Depth 1 on root AND /DavWWWRoot/
                r = requests.request("PROPFIND", f"{base}/", headers={"Depth": "1"})
                self.assertEqual(r.status_code, 207)
                root_xml = ET.fromstring(r.content)
                hrefs = [el.text for el in root_xml.findall(".//{DAV:}href")]
                self.assertIn("/", hrefs)
                self.assertIn(f"/{thai_dir}/", hrefs)
                self.assertIn("/Archive/", hrefs)
                quota_els = root_xml.findall(".//{DAV:}quota-available-bytes")
                self.assertTrue(len(quota_els) >= 1 and int(quota_els[0].text) >= 10_000_000_000)

                r_dav = requests.request("PROPFIND", f"{base}/DavWWWRoot/", headers={"Depth": "0"})
                self.assertEqual(r_dav.status_code, 207)
                dav_hrefs = [el.text for el in ET.fromstring(r_dav.content).findall(".//{DAV:}href")]
                self.assertIn("/DavWWWRoot/", dav_hrefs)

                # 7. HEAD + GET full + GET Range 206
                r = requests.head(file_url)
                self.assertEqual(r.status_code, 200)
                self.assertEqual(int(r.headers["Content-Length"]), len(payload))

                r = requests.get(file_url)
                self.assertEqual(r.status_code, 200)
                self.assertEqual(r.content, payload)

                r = requests.get(file_url, headers={"Range": "bytes=100-199"})
                self.assertEqual(r.status_code, 206)
                self.assertEqual(r.content, payload[100:200])

                r = requests.get(f"{base}/{thai_dir}/chunked.txt")
                self.assertEqual(r.status_code, 200)
                self.assertEqual(r.content, chunk_payload)

                # 8. MOVE (same-folder rename)
                renamed_url = f"{base}/{thai_dir}/manual_v2.pdf"
                r = requests.request("MOVE", file_url, headers={"Destination": renamed_url})
                self.assertEqual(r.status_code, 201)
                self.assertEqual(requests.get(file_url).status_code, 404)
                self.assertEqual(requests.get(renamed_url).content, payload)

                # 9. COPY (cross-folder streaming file copy)
                copied_url = f"{base}/Archive/manual_copy.pdf"
                r = requests.request("COPY", renamed_url, headers={"Destination": copied_url})
                self.assertEqual(r.status_code, 201)
                self.assertEqual(requests.get(copied_url).content, payload)

                # 10. MOVE (cross-folder recursive directory move)
                moved_dir_url = f"{base}/Archive/{thai_dir}"
                r = requests.request("MOVE", f"{base}/{thai_dir}", headers={"Destination": moved_dir_url})
                self.assertEqual(r.status_code, 201)
                self.assertEqual(requests.get(f"{moved_dir_url}/manual_v2.pdf").content, payload)
                self.assertEqual(requests.get(f"{moved_dir_url}/chunked.txt").content, chunk_payload)
                self.assertEqual(requests.request("PROPFIND", f"{base}/{thai_dir}").status_code, 404)

                # 11. DELETE
                r = requests.delete(copied_url)
                self.assertEqual(r.status_code, 204)
                self.assertEqual(requests.get(copied_url).status_code, 404)

                # 12. WindowsDriveMounter non-Windows lifecycle check
                if sys.platform != "win32":
                    mounter = WindowsDriveMounter()
                    ok, _msg = mounter.mount(client, "P:", device_name="PyTestHost", allow_write=True)
                    self.assertTrue(ok)
                    self.assertTrue(mounter.is_mounted)
                    self.assertEqual(mounter.mounted_drive, "P:")
                    mounter.unmount()
                    self.assertFalse(mounter.is_mounted)
            finally:
                dav.stop()
                client.close()
                httpd.shutdown()
                httpd.server_close()

    def test_stale_drive_parser_and_ping_health_check(self):
        from pocketcloud_webdav import _parse_pocketcloud_net_use_entries

        sample_net_use = """
Status       Local     Remote                    Network
-------------------------------------------------------------------------------
Unavailable  P:        \\\\localhost@54321\\DavWWWRoot   Web Client Network
OK           Q:        http://localhost:54322/          Web Client Network
OK           Z:        \\\\192.168.1.10\\MyNAS            Microsoft Windows Network
Disconnected Y:        \\\\fileserver\\Docs               Microsoft Windows Network
The command completed successfully.
"""
        parsed = _parse_pocketcloud_net_use_entries(sample_net_use)
        self.assertEqual(
            parsed,
            [
                ("P:", r"\\localhost@54321\DavWWWRoot", 54321),
                ("Q:", "http://localhost:54322/", 54322),
            ],
        )

        # Verify ping() returns True when server is up and False immediately when server drops
        with tempfile.TemporaryDirectory() as tmp:
            _MockPocketCloudHandler.root_dir = tmp
            httpd = socketserver.ThreadingTCPServer(("127.0.0.1", 0), _MockPocketCloudHandler)
            port = httpd.server_address[1]
            t = threading.Thread(target=httpd.serve_forever, daemon=True)
            t.start()
            client = CloudApiClient(f"http://127.0.0.1:{port}", "654321")
            try:
                self.assertTrue(client.ping(timeout=2.0))
            finally:
                httpd.shutdown()
                httpd.server_close()
            self.assertFalse(client.ping(timeout=1.5))
            client.close()


if __name__ == "__main__":
    unittest.main()
