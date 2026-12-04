"""
PocketCloud Client Desktop Entrypoint (.exe / Python).
Supports `--self-test` for automated Windows CI verification of the compiled `.exe`.
"""
import sys


def run_self_test() -> int:
    from pocketcloud_protocol import (
        decrypt_aes_gcm,
        derive_aes_key,
        encrypt_aes_gcm,
        normalize_base_url,
        parse_connection_link,
        room_topic_hash,
    )
    import pocketcloud_api  # noqa: F401
    import pocketcloud_gui  # noqa: F401

    key = derive_aes_key("K7M-9P2", "123456")
    assert len(key) == 32
    plain = b"PocketCloud Windows EXE Self-Test OK"
    assert decrypt_aes_gcm(key, encrypt_aes_gcm(key, plain)) == plain
    assert len(room_topic_hash("K7M9P2")) == 32
    assert normalize_base_url("192.168.1.42") == "http://192.168.1.42:8080"
    parsed = parse_connection_link(
        "pocketcloud://connect?url=http%3A%2F%2F192.168.1.42%3A8080&pin=123456&name=Host&cid=K7M9P2"
    )
    assert parsed is not None and parsed.cloud_id == "K7M9P2" and parsed.pin == "123456"
    print("PocketCloudClient self-test PASSED!")
    return 0


def main() -> None:
    if "--self-test" in sys.argv:
        sys.exit(run_self_test())
    from pocketcloud_gui import run_gui

    run_gui()


if __name__ == "__main__":
    main()
