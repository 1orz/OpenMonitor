#!/usr/bin/env python3
"""
Live tail of the OpenMonitor daemon's snapshot stream.

Prints the daemon's JSON payload verbatim — one frame per line. Pipe to `jq`
if you want filtering or pretty-printing.

By default subscribes to every on-demand topic the daemon offers
(thermal_zones, proc_top), so the snapshot is fully populated. Use the
opt-out flags to drop topics you don't need (saves daemon CPU at high
sample rates).

Usage:
    scripts/daemon-tail.py <host> [--port 9876] [--interval-ms 500]
                                  [--no-zones] [--no-procs]
                                  [--threads-pid PID]

Examples:
    # The daemon listens on loopback only — forward the port first:
    adb forward tcp:9876 tcp:9876
    scripts/daemon-tail.py 127.0.0.1 | jq .

    # Drop the thermal zone list when you only care about top processes:
    scripts/daemon-tail.py 127.0.0.1 --no-zones | jq '.procs.top'

    # Sample threads of the OpenMonitor app (find PID first via `ps -A`):
    scripts/daemon-tail.py 127.0.0.1 --threads-pid 12345 | jq '.procs.threads'

Wire format mirrors `daemon-rust/src/ipc.rs`:
    [u32 BE payload_len] [payload_len bytes UTF-8 JSON]
    Hello: client sends {"cmd":"hello","proto_version":7}, daemon answers
    auth_ok (or auth_fail with a reason), then client sends commands.
    adb-forwarded connections arrive as uid shell (2000): use a shell daemon
    (Shizuku / ADB mode) or `adb root` (see daemon-rust/src/peer_uid.rs).
"""
import argparse
import json
import socket
import struct
import sys

PROTOCOL_VERSION = 7


def read_frame(sock: socket.socket) -> bytes:
    header = recv_exact(sock, 4)
    (length,) = struct.unpack(">I", header)
    return recv_exact(sock, length)


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError(f"peer closed (got {len(buf)}/{n} bytes)")
        buf.extend(chunk)
    return bytes(buf)


def write_frame(sock: socket.socket, payload: dict) -> None:
    body = json.dumps(payload).encode("utf-8")
    sock.sendall(struct.pack(">I", len(body)) + body)


def main() -> int:
    ap = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    ap.add_argument("host")
    ap.add_argument("--port", type=int, default=9876)
    ap.add_argument("--interval-ms", type=int, default=500)
    ap.add_argument("--no-zones", action="store_true",
                    help="don't subscribe to thermal_zones (saves daemon CPU)")
    ap.add_argument("--no-procs", action="store_true",
                    help="don't subscribe to proc_top (saves daemon CPU)")
    ap.add_argument("--threads-pid", type=int, default=0,
                    help="sample threads of this PID (0 = off, the default)")
    args = ap.parse_args()

    # Line-buffer stdout so that piping to file or paging shows snapshots
    # incrementally instead of waiting for an 8 KB block to fill.
    try:
        sys.stdout.reconfigure(line_buffering=True)
    except AttributeError:
        pass

    sock = socket.create_connection((args.host, args.port), timeout=5)
    sock.settimeout(None)
    print(f"[+] connected to {args.host}:{args.port}", file=sys.stderr)

    write_frame(sock, {"cmd": "hello", "proto_version": PROTOCOL_VERSION})
    auth_payload = read_frame(sock)
    auth = json.loads(auth_payload)
    if auth.get("type") != "auth_ok":
        print(f"[!] expected auth_ok, got: {auth_payload!r}", file=sys.stderr)
        return 1
    print(
        f"[+] auth_ok proto=v{auth['version']} server={auth['daemon_version']}@{auth['git_commit']} "
        f"runner={auth['runner']} pid={auth['pid']}",
        file=sys.stderr,
    )

    topics = {
        "cmd": "set_topics",
        "thermal_zones": not args.no_zones,
        "proc_top": not args.no_procs,
        "threads_pid": args.threads_pid,
    }
    write_frame(sock, topics)
    write_frame(sock, {"cmd": "subscribe", "interval_ms": args.interval_ms})
    print(
        f"[+] subscribed @ {args.interval_ms}ms  "
        f"zones={topics['thermal_zones']}  procs={topics['proc_top']}  "
        f"threads_pid={topics['threads_pid']}",
        file=sys.stderr,
    )

    while True:
        frame = read_frame(sock)
        # Print the daemon's JSON exactly as received — no re-serialization,
        # no pretty-printing, no field filtering. One frame per line keeps it
        # NDJSON-compatible (jq -c, grep, etc).
        sys.stdout.buffer.write(frame)
        sys.stdout.buffer.write(b"\n")
        sys.stdout.buffer.flush()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        print("\n[+] disconnected", file=sys.stderr)
