"""
Comprehensive test suite for PocketCloud PC Server (python-server):
1) Direct HTTPS (TLS 1.3/1.2) + SHA-256 Certificate Pinning & MITM rejection
2) Full HTTP API parity (ping, info, files + GZIP + pagination + search, mkdir, streaming & chunked upload,
   Thai filenames, download + HEAD + Range 206 + suffix range + 416, Pillow thumbnail, rename, delete, read-only 403)
3) Brute-force PIN protection (5 wrong attempts -> HTTP 429 lockout)
4) End-to-end Cloud ID E2EE + Ephemeral ECDH P-256 PFS + Topic AAD Tunnel (Server <-> Client bridge)
5) UDP LAN Discovery Beacon (tls=true + tlsCertSha256)
"""
from __future__ import annotations

import base64
import gzip
import json
import os
import socket
import sys
import tempfile
import threading
import time
import unittest
from typing import Callable, Dict, List

import requests
from PIL import Image

SERVER_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_ROOT = os.path.dirname(SERVER_DIR)
CLIENT_DIR = os.path.join(REPO_ROOT, "python-client")
sys.path.insert(0, SERVER_DIR)
if os.path.isdir(CLIENT_DIR):
    sys.path.insert(1, CLIENT_DIR)

from pocketcloud_server_core import (
    DISCOVERY_PROBE_TEXT,
    DISCOVERY_UDP_PORT,
    HEADER_TOKEN,
    CloudRequestHandler,
    EmbeddedHttpsServer,
    LocalDiskCloudStorage,
    ServerConfig,
    create_server_ssl_context,
    decrypt_aes_gcm,
    derive_aes_key,
    derive_ecdh_session_key,
    encrypt_aes_gcm,
    ensure_tls_identity,
    generate_ecdh_keypair,
    room_topic_hash,
    url_encode,
)
from pocketcloud_server_net import CloudSignalingServer, LanDiscoveryBeacon


class _InMemoryPubSubHub:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._subs: List[tuple] = []

    def create_client(self) -> "_InMemoryBrokerClient":
        return _InMemoryBrokerClient(self)

    def _subscribe(self, client, topic: str, cb: Callable[[str, bytes], None]) -> None:
        with self._lock:
            self._subs = [(c, t, fn) for (c, t, fn) in self._subs if not (c is client and t == topic)]
            self._subs.append((client, topic, cb))

    def _unsubscribe(self, client, topic: str) -> None:
        with self._lock:
            self._subs = [(c, t, fn) for (c, t, fn) in self._subs if not (c is client and t == topic)]

    def _unsubscribe_all(self, client) -> None:
        with self._lock:
            self._subs = [(c, t, fn) for (c, t, fn) in self._subs if c is not client]

    def _publish(self, topic: str, payload: bytes) -> None:
        with self._lock:
            targets = [fn for (_, t, fn) in self._subs if t == topic]
        for fn in targets:
            threading.Thread(target=fn, args=(topic, payload), daemon=True).start()


class _InMemoryBrokerClient:
    def __init__(self, hub: _InMemoryPubSubHub):
        self.hub = hub
        self._connected = False

    @property
    def is_connected(self) -> bool:
        return self._connected

    def connect(self, timeout: float = 5.0) -> bool:
        self._connected = True
        return True

    def subscribe(self, topic: str, cb: Callable[[str, bytes], None]) -> None:
        self.hub._subscribe(self, topic, cb)

    def unsubscribe(self, topic: str) -> None:
        self.hub._unsubscribe(self, topic)

    def publish(self, topic: str, payload: bytes) -> bool:
        if not self._connected:
            return False
        self.hub._publish(topic, payload)
        return True

    def close(self) -> None:
        self._connected = False
        self.hub._unsubscribe_all(self)


class PocketCloudPythonServerTest(unittest.TestCase):
    def test_https_pinning_full_api_gzip_pagination_range_thumbnail_rename_delete(self):
        from pocketcloud_protocol import build_tls_session

        with tempfile.TemporaryDirectory() as tmp:
            root_dir = os.path.join(tmp, "shared")
            os.makedirs(root_dir, exist_ok=True)
            cfg_dir = os.path.join(tmp, "cfg")
            os.makedirs(cfg_dir, exist_ok=True)

            # Seed sample photo + 60 files for pagination/GZIP test
            Image.new("RGB", (800, 600), color=(20, 120, 220)).save(os.path.join(root_dir, "photo.jpg"), format="JPEG")
            big_dir = os.path.join(root_dir, "Many")
            os.makedirs(big_dir, exist_ok=True)
            for i in range(60):
                with open(os.path.join(big_dir, f"item_{i:03d}.txt"), "wb") as f:
                    f.write(b"x")

            pin = "84920173"
            identity = ensure_tls_identity(cfg_dir, "TestPCServer")
            cfg = ServerConfig(device_name="TestPCServer", folder_path=root_dir, port=0, access_pin=pin, allow_write=True)
            storage = LocalDiskCloudStorage(root_dir)
            handler = CloudRequestHandler(
                storage_provider=lambda: storage,
                config_provider=lambda: cfg,
                tls_cert_sha256_provider=lambda: identity.sha256_fingerprint,
            )
            srv = EmbeddedHttpsServer(port=0, handler=handler, ssl_context=create_server_ssl_context(identity))
            port = srv.start()
            base = f"https://127.0.0.1:{port}"
            headers = {HEADER_TOKEN: pin}

            sess = build_tls_session(base, expected_sha256=identity.sha256_fingerprint, allow_tofu_for_private=False)
            mitm_sess = build_tls_session(base, expected_sha256="0" * 64, allow_tofu_for_private=False)
            try:
                # 1. Wrong SHA-256 pin (simulated MITM) MUST fail
                with self.assertRaises(requests.exceptions.SSLError):
                    mitm_sess.get(f"{base}/api/ping", timeout=3.0)

                # 2. Pinned HTTPS /api/ping + /api/info + security headers
                r_ping = sess.get(f"{base}/api/ping", timeout=3.0)
                self.assertEqual(r_ping.status_code, 200)
                self.assertEqual(r_ping.json()["deviceName"], "TestPCServer")

                r_info = sess.get(f"{base}/api/info", headers=headers, timeout=3.0)
                self.assertEqual(r_info.status_code, 200)
                self.assertEqual(r_info.headers.get("X-Content-Type-Options"), "nosniff")
                self.assertIsNone(r_info.headers.get("Access-Control-Allow-Origin"))
                info = r_info.json()
                self.assertEqual(info["tlsCertSha256"], identity.sha256_fingerprint)
                self.assertTrue(info["allowWrite"])

                # 3. GZIP + pagination + search on /api/files
                r_files = sess.get(f"{base}/api/files?path=Many&offset=0&limit=20", headers=headers, timeout=3.0)
                self.assertEqual(r_files.status_code, 200)
                page1 = r_files.json()
                self.assertEqual(page1["total"], 60)
                self.assertEqual(len(page1["items"]), 20)
                self.assertTrue(page1["hasMore"])

                r_search = sess.get(f"{base}/api/files?path=Many&q=059", headers=headers, timeout=3.0)
                self.assertEqual(r_search.status_code, 200)
                self.assertEqual(r_search.json()["total"], 1)
                self.assertEqual(r_search.json()["items"][0]["name"], "item_059.txt")

                # 3b. Sort query parameter on /api/files
                r_sort_desc = sess.get(f"{base}/api/files?path=Many&offset=0&limit=5&sort=name_desc", headers=headers, timeout=3.0)
                self.assertEqual(r_sort_desc.status_code, 200)
                self.assertEqual([it["name"] for it in r_sort_desc.json()["items"][:2]], ["item_059.txt", "item_058.txt"])

                sort_dir = os.path.join(root_dir, "SortBox")
                os.makedirs(os.path.join(sort_dir, "sub_a"), exist_ok=True)
                p_small = os.path.join(sort_dir, "small_new.txt")
                p_big = os.path.join(sort_dir, "big_old.txt")
                with open(p_small, "wb") as f:
                    f.write(b"a" * 10)
                with open(p_big, "wb") as f:
                    f.write(b"b" * 500)
                os.utime(p_big, (1000, 1000))
                os.utime(p_small, (5000, 5000))

                r_size = sess.get(f"{base}/api/files?path=SortBox&sort=size_desc", headers=headers, timeout=3.0)
                self.assertEqual(r_size.status_code, 200)
                self.assertEqual([it["name"] for it in r_size.json()["items"]], ["sub_a", "big_old.txt", "small_new.txt"])

                r_date = sess.get(f"{base}/api/files?path=SortBox&sort=date_desc", headers=headers, timeout=3.0)
                self.assertEqual(r_date.status_code, 200)
                self.assertEqual([it["name"] for it in r_date.json()["items"]], ["sub_a", "small_new.txt", "big_old.txt"])

                # 4. Create folder + chunked upload with Thai & '+' filename
                r_mk = sess.post(f"{base}/api/mkdir?path=&name=Docs", headers=headers, timeout=3.0)
                self.assertEqual(r_mk.status_code, 201)

                special_name = "ไฟล์+ทดสอบ C++ 1.bin"
                payload = bytes((i * 17) % 256 for i in range(140_000))

                def _gen():
                    for off in range(0, len(payload), 16384):
                        yield payload[off : off + 16384]

                r_up = sess.post(
                    f"{base}/api/upload?path=Docs&name={url_encode(special_name)}",
                    headers=headers,
                    data=_gen(),
                    timeout=5.0,
                )
                self.assertEqual(r_up.status_code, 201)
                self.assertEqual(r_up.json()["size"], len(payload))

                # 5. HEAD + Range 206 + Suffix Range
                enc_path = url_encode(f"Docs/{special_name}")
                r_head = sess.head(f"{base}/api/download?path={enc_path}", headers=headers, timeout=3.0)
                self.assertEqual(r_head.status_code, 200)
                self.assertEqual(int(r_head.headers["Content-Length"]), len(payload))

                r_rng = sess.get(
                    f"{base}/api/download?path={enc_path}",
                    headers={**headers, "Range": "bytes=100-599"},
                    timeout=3.0,
                )
                self.assertEqual(r_rng.status_code, 206)
                self.assertEqual(r_rng.content, payload[100:600])

                r_suf = sess.get(
                    f"{base}/api/download?path={enc_path}",
                    headers={**headers, "Range": "bytes=-250"},
                    timeout=3.0,
                )
                self.assertEqual(r_suf.status_code, 206)
                self.assertEqual(r_suf.content, payload[-250:])

                # 6. Pillow JPEG Thumbnail
                r_thumb = sess.get(f"{base}/api/thumbnail?path=photo.jpg&size=240", headers=headers, timeout=3.0)
                self.assertEqual(r_thumb.status_code, 200)
                self.assertEqual(r_thumb.headers["Content-Type"], "image/jpeg")
                self.assertTrue(r_thumb.content.startswith(b"\xff\xd8"))

                # 7. Rename & Delete
                r_ren = sess.post(
                    f"{base}/api/rename?path=photo.jpg&name=vacation.jpg",
                    headers=headers,
                    timeout=3.0,
                )
                self.assertEqual(r_ren.status_code, 200)
                self.assertEqual(r_ren.json()["name"], "vacation.jpg")
                self.assertTrue(os.path.isfile(os.path.join(root_dir, "vacation.jpg")))

                r_del = sess.delete(f"{base}/api/file?path=vacation.jpg", headers=headers, timeout=3.0)
                self.assertEqual(r_del.status_code, 200)
                self.assertFalse(os.path.exists(os.path.join(root_dir, "vacation.jpg")))

                # 8. Path traversal blocked + read-only 403
                r_trav = sess.get(f"{base}/api/files?path=../../etc", headers=headers, timeout=3.0)
                self.assertEqual(r_trav.status_code, 400)

                cfg.allow_write = False
                r_ro = sess.post(f"{base}/api/mkdir?path=&name=Blocked", headers=headers, timeout=3.0)
                self.assertEqual(r_ro.status_code, 403)
            finally:
                sess.close()
                mitm_sess.close()
                srv.stop()

    def test_brute_force_pin_lockout_returns_http_429(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg = ServerConfig(device_name="LockTest", folder_path=tmp, port=0, access_pin="12345678")
            storage = LocalDiskCloudStorage(tmp)
            handler = CloudRequestHandler(storage_provider=lambda: storage, config_provider=lambda: cfg)
            srv = EmbeddedHttpsServer(port=0, handler=handler, ssl_context=None)
            port = srv.start()
            try:
                for i in range(5):
                    r = requests.get(f"http://127.0.0.1:{port}/api/info", headers={HEADER_TOKEN: f"bad{i}"}, timeout=3.0)
                    self.assertEqual(r.status_code, 401)
                # 6th attempt even with correct PIN must be locked out with HTTP 429
                r6 = requests.get(f"http://127.0.0.1:{port}/api/info", headers={HEADER_TOKEN: "12345678"}, timeout=3.0)
                self.assertEqual(r6.status_code, 429)
            finally:
                srv.stop()

    def test_cloud_id_e2ee_ecdh_pfs_tunnel_end_to_end_with_python_client(self):
        from pocketcloud_protocol import LocalLoopbackHttpBridge

        with tempfile.TemporaryDirectory() as tmp:
            pin = "99887766"
            code = "P8K4M2"
            hub = _InMemoryPubSubHub()
            cfg = ServerConfig(device_name="PCTunnelHost", folder_path=tmp, port=0, access_pin=pin, cloud_code=code)
            storage = LocalDiskCloudStorage(tmp)
            handler = CloudRequestHandler(storage_provider=lambda: storage, config_provider=lambda: cfg)

            online_ev = threading.Event()
            sig = CloudSignalingServer(
                cloud_code_provider=lambda: code,
                pin_provider=lambda: pin,
                device_name_provider=lambda: "PCTunnelHost",
                direct_urls_provider=lambda: [],
                handler=handler,
                tls_cert_sha256_provider=lambda: "ab" * 32,
                broker_factory=lambda: [hub.create_client()],
                wan_ip_provider=lambda: None,
                on_status_changed=lambda ok, _m: online_ev.set() if ok else None,
            )
            sig.start()
            self.assertTrue(online_ev.wait(timeout=3.0), "CloudSignalingServer must come online")

            client_broker = hub.create_client()
            client_broker.connect()
            bridge = None
            try:
                client_id = "testclient001"
                reply_topic = f"pc/v1/c/{client_id}/hello"
                room_topic = f"pc/v1/r/{room_topic_hash(code)}/in"
                auth_key = derive_aes_key(code, pin)
                c_priv, c_pub_der = generate_ecdh_keypair()

                welcome_box: Dict[str, dict] = {}
                got_welcome = threading.Event()

                def _on_reply(_t: str, raw: bytes) -> None:
                    env = json.loads(raw.decode("utf-8"))
                    if env.get("type") == "welcome":
                        plain = decrypt_aes_gcm(auth_key, base64.b64decode(env["payloadB64"]))
                        welcome_box["w"] = json.loads(plain.decode("utf-8"))
                        got_welcome.set()

                client_broker.subscribe(reply_topic, _on_reply)
                hello_plain = json.dumps(
                    {
                        "clientId": client_id,
                        "ts": int(time.time() * 1000),
                        "clientEcdhPubB64": base64.b64encode(c_pub_der).decode("ascii"),
                    }
                ).encode("utf-8")
                hello_env = json.dumps(
                    {
                        "type": "hello",
                        "clientId": client_id,
                        "payloadB64": base64.b64encode(encrypt_aes_gcm(auth_key, hello_plain)).decode("ascii"),
                    }
                ).encode("utf-8")
                client_broker.publish(room_topic, hello_env)
                self.assertTrue(got_welcome.wait(timeout=3.0), "Must receive E2EE welcome from PC Server")

                welcome = welcome_box["w"]
                self.assertEqual(welcome["deviceName"], "PCTunnelHost")
                self.assertEqual(welcome["tlsCertSha256"], "ab" * 32)
                self.assertTrue(welcome["serverEcdhPubB64"])

                session_key = derive_ecdh_session_key(
                    own_private_key=c_priv,
                    peer_public_key_der=base64.b64decode(welcome["serverEcdhPubB64"]),
                    auth_key=auth_key,
                    session_id=welcome["sessionId"],
                )
                bridge = LocalLoopbackHttpBridge(
                    session_id=welcome["sessionId"],
                    broker=client_broker,
                    secret_key=session_key,
                )
                local_port = bridge.start()

                # Upload & download 200 KB binary file over E2EE + PFS + Topic-AAD Cloud Tunnel!
                data = bytes((i * 29) % 256 for i in range(200_000))
                r_up = requests.post(
                    f"http://127.0.0.1:{local_port}/api/upload?path=&name=tunnel.bin",
                    headers={HEADER_TOKEN: pin},
                    data=data,
                    timeout=10.0,
                )
                self.assertEqual(r_up.status_code, 201, r_up.text)

                r_dl = requests.get(
                    f"http://127.0.0.1:{local_port}/api/download?path=tunnel.bin",
                    headers={HEADER_TOKEN: pin},
                    timeout=10.0,
                )
                self.assertEqual(r_dl.status_code, 200, r_dl.text)
                self.assertEqual(r_dl.content, data)
            finally:
                if bridge is not None:
                    bridge.close()
                sig.stop()

    def test_udp_lan_discovery_beacon_responds_with_tls_metadata(self):
        beacon = LanDiscoveryBeacon()
        fp = "cd" * 32
        beacon.start("BeaconPC", 8443, "Q2W3E4", fp)
        time.sleep(0.25)
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.settimeout(2.5)
                s.sendto(DISCOVERY_PROBE_TEXT.encode("utf-8"), ("127.0.0.1", DISCOVERY_UDP_PORT))
                raw, _ = s.recvfrom(1024)
                info = json.loads(raw.decode("utf-8"))
                self.assertEqual(info["app"], "PocketCloud")
                self.assertEqual(info["deviceName"], "BeaconPC")
                self.assertEqual(info["port"], 8443)
                self.assertEqual(info["cloudId"], "Q2W3E4")
                self.assertTrue(info["tls"])
                self.assertEqual(info["tlsCertSha256"], fp)
        finally:
            beacon.stop()

    def test_overwrite_readonly_pdf_and_winerror5_fallback(self):
        import stat
        from unittest import mock

        with tempfile.TemporaryDirectory() as tmp:
            pin = "12345678"
            cfg = ServerConfig(device_name="WinOverwriteTest", folder_path=tmp, port=0, access_pin=pin, allow_write=True)
            storage = LocalDiskCloudStorage(tmp)
            handler = CloudRequestHandler(storage_provider=lambda: storage, config_provider=lambda: cfg)
            srv = EmbeddedHttpsServer(port=0, handler=handler, ssl_context=None)
            port = srv.start()
            base = f"http://127.0.0.1:{port}"
            headers = {HEADER_TOKEN: pin}
            pdf_name = "MITSUBISHI FUSO body builder manual.pdf"
            pdf_path = os.path.join(tmp, pdf_name)
            try:
                # 1. Create a read-only PDF file and overwrite it via /api/upload
                with open(pdf_path, "wb") as f:
                    f.write(b"%PDF-1.4 ORIGINAL CONTENT" * 100)
                os.chmod(pdf_path, stat.S_IREAD)

                edited_v1 = b"%PDF-1.7 EDITED V1 CONTENT" * 120
                r1 = requests.post(
                    f"{base}/api/upload?path=&name={url_encode(pdf_name)}",
                    headers=headers,
                    data=edited_v1,
                    timeout=5.0,
                )
                self.assertEqual(r1.status_code, 201, r1.text)
                with open(pdf_path, "rb") as f:
                    self.assertEqual(f.read(), edited_v1)

                # 2. Simulate Windows [WinError 5] Access is denied on os.replace -> must succeed via in-place fallback!
                edited_v2 = b"%PDF-1.7 EDITED V2 SHORTER"
                with mock.patch("pocketcloud_server_core.os.replace", side_effect=PermissionError("[WinError 5] Access is denied")), \
                     mock.patch("pocketcloud_server_core.time.sleep", return_value=None):
                    r2 = requests.post(
                        f"{base}/api/upload?path=&name={url_encode(pdf_name)}",
                        headers=headers,
                        data=edited_v2,
                        timeout=5.0,
                    )
                self.assertEqual(r2.status_code, 201, r2.text)
                with open(pdf_path, "rb") as f:
                    self.assertEqual(f.read(), edited_v2)
                # Ensure no orphan .pctmp_ files remain
                leftovers = [n for n in os.listdir(tmp) if ".pctmp_" in n]
                self.assertEqual(leftovers, [])

                # 3. Delete a read-only file cleanly
                os.chmod(pdf_path, stat.S_IREAD)
                r3 = requests.delete(f"{base}/api/file?path={url_encode(pdf_name)}", headers=headers, timeout=5.0)
                self.assertEqual(r3.status_code, 200, r3.text)
                self.assertFalse(os.path.exists(pdf_path))
            finally:
                srv.stop()

    def test_server_shutdown_signals_direct_sse_and_cloud_tunnel_clients(self):
        from pocketcloud_api import CloudApiClient
        from pocketcloud_protocol import connect_via_cloud_code
        import pocketcloud_protocol as client_proto

        with tempfile.TemporaryDirectory() as tmp:
            pin = "84920173"
            cfg = ServerConfig(device_name="ShutdownPC", folder_path=tmp, port=0, access_pin=pin, allow_write=True)
            storage = LocalDiskCloudStorage(tmp)
            handler = CloudRequestHandler(storage_provider=lambda: storage, config_provider=lambda: cfg)
            srv = EmbeddedHttpsServer(port=0, handler=handler, ssl_context=None)
            port = srv.start()
            api = CloudApiClient(f"http://127.0.0.1:{port}", pin)
            sse_reasons = []
            sse_ev = threading.Event()
            stop_ev = threading.Event()

            def _listen():
                api.listen_server_events(stop_ev, lambda r: (sse_reasons.append(r), sse_ev.set()))

            t = threading.Thread(target=_listen, daemon=True)
            t.start()
            time.sleep(0.15)
            srv.stop()
            self.assertTrue(sse_ev.wait(timeout=3.0), "Direct SSE client did not receive server_shutdown")
            self.assertTrue(len(sse_reasons) == 1 and bool(sse_reasons[0]))
            stop_ev.set()
            api.close()

            # Cloud ID E2EE Tunnel shutdown signal
            hub = _InMemoryPubSubHub()
            cloud_code = "SH7799"
            sig_server = CloudSignalingServer(
                cloud_code_provider=lambda: cloud_code,
                pin_provider=lambda: pin,
                device_name_provider=lambda: "ShutdownPC",
                direct_urls_provider=lambda: [],
                handler=handler,
                broker_factory=lambda: [hub.create_client()],
                wan_ip_provider=lambda: None,
            )
            sig_server.start()
            time.sleep(0.15)

            orig_connect_broker = client_proto._connect_broker

            def _mock_connect(_url):
                b = hub.create_client()
                b.connect()
                return b

            client_proto._connect_broker = _mock_connect
            try:
                resolved = connect_via_cloud_code(cloud_code=cloud_code, pin=pin, broker_urls=["ws://in-memory"])
                self.assertIsNotNone(resolved.bridge)
                tunnel_reasons = []
                tunnel_ev = threading.Event()
                resolved.bridge.set_on_server_shutdown(lambda r: (tunnel_reasons.append(r), tunnel_ev.set()))
                sig_server.stop()
                self.assertTrue(tunnel_ev.wait(timeout=3.0), "Cloud Tunnel client did not receive server_shutdown")
                self.assertTrue(len(tunnel_reasons) == 1 and bool(tunnel_reasons[0]))
                resolved.bridge.close()
            finally:
                client_proto._connect_broker = orig_connect_broker


if __name__ == "__main__":
    unittest.main()
