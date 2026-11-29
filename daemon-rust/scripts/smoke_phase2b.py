#!/usr/bin/env python3
"""
Phase 2B end-to-end smoke test — connects to the daemon's TCP/JSON IPC,
performs the HMAC-SHA256 handshake, calls `diag_subscribe`, and prints
every `diag_indication` frame the daemon pushes for ~10 seconds.

Usage:
    python3 smoke_phase2b.py <device-host>:<port>

Example:
    adb forward tcp:9876 tcp:9876
    python3 smoke_phase2b.py 127.0.0.1:9876

The daemon listens on 127.0.0.1:9876 only, so reach it via `adb forward`.

Expected output:
    [smoke] auth_ok daemon_version=... pid=...
    [smoke] subscribed=true
    [smoke] PUSH source=sig_info ts_us=... payload={...}
    [smoke] PUSH source=sig_info ts_us=... payload={...}
    ...
"""

import hashlib
import hmac
import json
import os
import secrets
import socket
import struct
import sys
import time

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
LOCAL_PROPS = os.path.join(REPO_ROOT, "local.properties")
PROTOCOL_VERSION = 6


def load_handshake_key() -> bytes:
    with open(LOCAL_PROPS) as f:
        for line in f:
            if line.startswith("daemon.handshake.key="):
                hex_str = line.split("=", 1)[1].strip()
                return bytes.fromhex(hex_str)
    raise SystemExit("daemon.handshake.key missing from local.properties")


def write_frame(sock: socket.socket, obj: dict) -> None:
    payload = json.dumps(obj).encode("utf-8")
    sock.sendall(struct.pack(">I", len(payload)) + payload)


def read_frame(sock: socket.socket) -> dict | None:
    hdr = b""
    while len(hdr) < 4:
        chunk = sock.recv(4 - len(hdr))
        if not chunk:
            return None
        hdr += chunk
    length = struct.unpack(">I", hdr)[0]
    body = b""
    while len(body) < length:
        chunk = sock.recv(length - len(body))
        if not chunk:
            return None
        body += chunk
    return json.loads(body.decode("utf-8"))


def compute_proof(role: bytes, c_nonce: bytes, s_nonce: bytes, key: bytes) -> str:
    msg = role + b"\0" + c_nonce + s_nonce
    return hmac.new(key, msg, hashlib.sha256).hexdigest()


def handshake(sock: socket.socket, key: bytes) -> dict:
    c_nonce = secrets.token_bytes(32)
    write_frame(sock, {
        "cmd": "hello",
        "proto_version": PROTOCOL_VERSION,
        "client_nonce": c_nonce.hex(),
    })
    server_hello = read_frame(sock)
    assert server_hello and server_hello.get("type") == "server_hello", (
        f"bad server_hello: {server_hello}"
    )
    s_nonce = bytes.fromhex(server_hello["server_nonce"])
    expected_s_proof = compute_proof(b"S2C", c_nonce, s_nonce, key)
    assert server_hello["server_proof"] == expected_s_proof, "server_proof mismatch"

    c_proof = compute_proof(b"C2S", c_nonce, s_nonce, key)
    write_frame(sock, {"cmd": "auth_response", "client_proof": c_proof})
    auth_ok = read_frame(sock)
    assert auth_ok and auth_ok.get("type") == "auth_ok", f"auth_fail: {auth_ok}"
    return auth_ok


def main(target: str, watch_secs: float = 30.0) -> int:
    host, port = target.split(":")
    key = load_handshake_key()
    print(f"[smoke] connecting to {host}:{port}")
    sock = socket.create_connection((host, int(port)), timeout=5)
    sock.settimeout(15.0)

    auth_ok = handshake(sock, key)
    print(
        f"[smoke] auth_ok daemon_version={auth_ok.get('daemon_version')} "
        f"git_commit={auth_ok.get('git_commit')} pid={auth_ok.get('pid')}"
    )

    # Probe DIAG status
    write_frame(sock, {"cmd": "diag_status", "id": 1})
    while True:
        f = read_frame(sock)
        assert f, "daemon closed during diag_status"
        if f.get("type") == "response" and f.get("id") == 1:
            print(f"[smoke] diag_status ok={f['ok']} data={f.get('data')}")
            break

    # Subscribe
    write_frame(sock, {"cmd": "diag_subscribe", "id": 2})
    while True:
        f = read_frame(sock)
        assert f, "daemon closed during diag_subscribe"
        if f.get("type") == "response" and f.get("id") == 2:
            assert f["ok"], f"diag_subscribe failed: {f.get('err')}"
            print(f"[smoke] subscribed={f['data']['subscribed']}")
            break

    # Watch indications
    print(f"[smoke] watching for indications for {watch_secs}s …")
    sock.settimeout(0.5)
    deadline = time.time() + watch_secs
    counts: dict[str, int] = {}
    first_ts: dict[str, int] = {}
    last_ts: dict[str, int] = {}
    examples: dict[str, dict] = {}
    while time.time() < deadline:
        try:
            f = read_frame(sock)
        except socket.timeout:
            continue
        if not f:
            print("[smoke] daemon disconnected")
            break
        if f.get("type") != "diag_indication":
            continue
        src = f.get("source", "?")
        counts[src] = counts.get(src, 0) + 1
        first_ts.setdefault(src, f.get("ts_us", 0))
        last_ts[src] = f.get("ts_us", 0)
        examples[src] = f.get("payload", {})
        if counts[src] <= 2:
            payload_str = json.dumps(f.get("payload", {}), separators=(",", ":"))
            if len(payload_str) > 220:
                payload_str = payload_str[:220] + "…"
            print(f"[smoke] PUSH source={src} ts_us={f.get('ts_us')} payload={payload_str}")

    print()
    print(f"[smoke] === summary after {watch_secs}s ===")
    for src, n in sorted(counts.items()):
        span_ms = (last_ts[src] - first_ts[src]) / 1000.0
        rate = (n - 1) / (span_ms / 1000.0) if span_ms > 0 and n > 1 else 0.0
        print(f"  {src:20s} count={n:3d} span={span_ms:6.1f}ms rate≈{rate:.2f} Hz")
    if not counts:
        print("  (no indications received)")

    write_frame(sock, {"cmd": "diag_unsubscribe", "id": 3})
    sock.close()
    return 0 if counts else 1


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__, file=sys.stderr)
        sys.exit(2)
    secs = float(sys.argv[2]) if len(sys.argv) > 2 else 30.0
    sys.exit(main(sys.argv[1], watch_secs=secs))
