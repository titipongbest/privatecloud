"""
PocketCloud Server Desktop Entrypoint (.exe / Python).
Supports:
  --self-test    Automated CI verification of compiled PocketCloudServer.exe
  --headless     Run server in CLI/background mode without GUI
                 (--folder <dir> [--port 8080] [--pin <pin>] [--read-only])
"""
from __future__ import annotations

import argparse
import hashlib
import io
import os
import signal
import ssl
import sys
import tempfile
import time


def run_self_test() -> int:
    import socket
    from PIL import Image

    from pocketcloud_server_core import (
        CloudRequestHandler,
        EmbeddedHttpsServer,
        LocalDiskCloudStorage,
        ServerConfig,
        build_connection_link,
        create_server_ssl_context,
        decrypt_aes_gcm,
        derive_aes_key,
        derive_ecdh_session_key,
        encrypt_aes_gcm,
        ensure_tls_identity,
        generate_ecdh_keypair,
    )
    import pocketcloud_server_net  # noqa: F401
    import pocketcloud_server_gui  # noqa: F401

    # 1. Crypto + ECDH P-256 PFS + AAD check
    key = derive_aes_key("K7M-9P2", "84920173")
    assert len(key) == 32
    msg = b"PocketCloud PC Server Self-Test OK"
    assert decrypt_aes_gcm(key, encrypt_aes_gcm(key, msg, b"topic-1"), b"topic-1") == msg
    c_priv, c_pub = generate_ecdh_keypair()
    s_priv, s_pub = generate_ecdh_keypair()
    assert derive_ecdh_session_key(c_priv, s_pub, key, "s1") == derive_ecdh_session_key(s_priv, c_pub, key, "s1")

    # 2. Live TLS 1.3/1.2 HTTPS server + thumbnail + PIN auth check
    with tempfile.TemporaryDirectory() as tmp:
        img_path = os.path.join(tmp, "sample.jpg")
        Image.new("RGB", (640, 480), color=(30, 144, 255)).save(img_path, format="JPEG")

        identity = ensure_tls_identity(tmp, "SelfTestPC")
        assert len(identity.sha256_fingerprint) == 64

        cfg = ServerConfig(device_name="SelfTestPC", folder_path=tmp, port=0, access_pin="87654321")
        storage = LocalDiskCloudStorage(tmp)
        handler = CloudRequestHandler(
            storage_provider=lambda: storage,
            config_provider=lambda: cfg,
            tls_cert_sha256_provider=lambda: identity.sha256_fingerprint,
        )
        srv = EmbeddedHttpsServer(port=0, handler=handler, ssl_context=create_server_ssl_context(identity))
        port = srv.start()
        try:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            with socket.create_connection(("127.0.0.1", port), timeout=3.0) as raw:
                with ctx.wrap_socket(raw, server_hostname="127.0.0.1") as tls:
                    der = tls.getpeercert(binary_form=True)
                    assert der is not None
                    assert hashlib.sha256(der).hexdigest().lower() == identity.sha256_fingerprint
                    tls.sendall(
                        b"GET /api/info HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Cloud-Token: 87654321\r\nConnection: close\r\n\r\n"
                    )
                    resp = b""
                    while True:
                        chunk = tls.recv(4096)
                        if not chunk:
                            break
                        resp += chunk
                    assert b"200 OK" in resp and b"SelfTestPC" in resp
                    assert identity.sha256_fingerprint.encode("ascii") in resp

            thumb = storage.create_thumbnail_jpeg("sample.jpg", 200)
            assert thumb is not None and len(thumb) > 100
            link = build_connection_link(
                f"https://127.0.0.1:{port}", cfg.access_pin, cfg.device_name, cfg.cloud_code, identity.sha256_fingerprint
            )
            assert "&fp=" + identity.sha256_fingerprint in link
        finally:
            srv.stop()

    print("PocketCloudServer self-test PASSED!")
    return 0


def run_headless(args: argparse.Namespace) -> int:
    from pocketcloud_server_core import format_cloud_code_display, load_config, save_config
    from pocketcloud_server_net import PocketCloudServerController

    cfg = load_config()
    if args.folder:
        cfg.folder_path = os.path.abspath(args.folder)
    if args.port:
        cfg.port = args.port
    if args.pin is not None:
        cfg.access_pin = args.pin
    if args.read_only:
        cfg.allow_write = False
    save_config(cfg)

    ctrl = PocketCloudServerController(config=cfg, on_log=lambda line: print(line, flush=True))
    ctrl.start()
    print(f"Cloud ID : {format_cloud_code_display(cfg.cloud_code)}", flush=True)
    print(f"PIN      : {cfg.access_pin}", flush=True)
    print(f"Link     : {ctrl.build_current_connection_link()}", flush=True)

    stop_flag = False

    def _sig(_s, _f):
        nonlocal stop_flag
        stop_flag = True

    signal.signal(signal.SIGINT, _sig)
    signal.signal(signal.SIGTERM, _sig)
    try:
        while not stop_flag:
            time.sleep(0.5)
    finally:
        ctrl.stop()
    return 0


def main() -> None:
    if "--self-test" in sys.argv:
        sys.exit(run_self_test())

    if "--headless" in sys.argv:
        parser = argparse.ArgumentParser(description="PocketCloud PC Server")
        parser.add_argument("--headless", action="store_true")
        parser.add_argument("--folder", type=str, default="")
        parser.add_argument("--port", type=int, default=0)
        parser.add_argument("--pin", type=str, default=None)
        parser.add_argument("--read-only", action="store_true")
        args = parser.parse_args()
        sys.exit(run_headless(args))

    from pocketcloud_server_gui import run_gui

    run_gui()


if __name__ == "__main__":
    main()
