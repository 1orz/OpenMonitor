#!/usr/bin/env python3
"""ART streaming method trace (SLOW v2/v3) parser.

Aggregates self-time / call counts per (thread, method) and prints top-N hotspots.
Format reference: AOSP art/runtime/trace.cc
"""
import struct
import sys
from collections import defaultdict

ACTION_ENTER, ACTION_EXIT, ACTION_UNROLL = 0, 1, 2

SPECIAL_METHOD = 1   # u2 length + ASCII "mid\tclass\tmethod\tsig\tfile\n"
SPECIAL_THREAD = 2   # u2 ttid + u2 nlen + name
SPECIAL_TRACE_SUMMARY = 3
SPECIAL_END = 4


def parse(path):
    with open(path, "rb") as f:
        data = f.read()

    assert data[:4] == b"SLOW", "Not a SLOW trace"
    version = struct.unpack_from("<H", data, 4)[0]
    data_offset = struct.unpack_from("<H", data, 6)[0]
    start_us = struct.unpack_from("<Q", data, 8)[0]
    print(f"# version=0x{version:x} data_offset={data_offset} start_us={start_us}", file=sys.stderr)

    # v3 has record_size at offset 16
    if version >= 0xF3:
        record_size = struct.unpack_from("<H", data, 16)[0]
    else:
        record_size = 10  # v2: tid(2) + method_id_action(4) + time_delta(4)
    print(f"# record_size={record_size}", file=sys.stderr)

    threads = {}   # tid -> name
    methods = {}   # mid -> "class.method"
    # Per-thread state: stack of (mid, enter_time, accumulated_child_time)
    stacks = defaultdict(list)
    # Aggregates
    self_us = defaultdict(int)   # (tid, mid) -> microseconds
    total_us = defaultdict(int)  # (tid, mid) -> wall microseconds (top-of-stack only)
    call_count = defaultdict(int)
    method_self = defaultdict(int)  # mid -> total self us across threads
    method_calls = defaultdict(int)
    thread_busy = defaultdict(int)  # tid -> sum of self time across all methods (rough proxy)
    # Track shallowest active enter time per thread so we can compute true wall-on-cpu
    thread_first_enter = {}
    thread_last_exit = {}

    pos = data_offset
    n = len(data)
    rec_n = 0
    special_n = 0
    while pos < n:
        if n - pos < 2:
            break
        tid = struct.unpack_from("<H", data, pos)[0]
        if tid == 0:
            # Special record
            if pos + 3 > n:
                break
            stype = data[pos + 2]
            pos += 3
            if stype == SPECIAL_END:
                break
            elif stype == SPECIAL_THREAD:
                ttid, name_len = struct.unpack_from("<HH", data, pos)
                pos += 4
                name = data[pos:pos + name_len].decode("utf-8", errors="replace")
                pos += name_len
                threads[ttid] = name
                special_n += 1
            elif stype == SPECIAL_METHOD:
                # u2 length + ASCII payload
                slen = struct.unpack_from("<H", data, pos)[0]
                pos += 2
                raw = data[pos:pos + slen].decode("utf-8", errors="replace").rstrip("\n")
                pos += slen
                parts = raw.split("\t")
                # parts[0] = method id (decimal string in hex form)
                try:
                    mid = int(parts[0], 16)
                except ValueError:
                    mid = special_n  # fallback
                cls = parts[1] if len(parts) > 1 else "?"
                meth = parts[2] if len(parts) > 2 else "?"
                short = f"{cls}.{meth}"
                methods[mid] = short
                special_n += 1
            elif stype == SPECIAL_TRACE_SUMMARY:
                slen = struct.unpack_from("<I", data, pos)[0]
                pos += 4 + slen
            else:
                print(f"# unknown special type {stype} at {pos}", file=sys.stderr)
                break
            continue

        # Regular record
        if pos + record_size > n:
            break
        encoded, time_delta = struct.unpack_from("<II", data, pos + 2)
        action = encoded & 0x3
        mid = encoded & ~0x3
        pos += record_size
        rec_n += 1

        # microsecond timestamp = start_us + time_delta? actually time_delta is wall us since trace start
        ts = time_delta

        if action == ACTION_ENTER:
            stacks[tid].append([mid, ts, 0])  # [mid, enter, child_self_consumed]
            call_count[(tid, mid)] += 1
            method_calls[mid] += 1
        else:
            # exit or unroll
            st = stacks[tid]
            if not st:
                continue
            # Try to match top
            top = st[-1]
            if top[0] != mid:
                # Mismatch; pop until match (truncated traces happen)
                while st and st[-1][0] != mid:
                    st.pop()
                if not st:
                    continue
                top = st[-1]
            st.pop()
            dur = ts - top[1]
            if dur < 0:
                dur = 0
            self_dur = dur - top[2]
            if self_dur < 0:
                self_dur = 0
            self_us[(tid, mid)] += self_dur
            total_us[(tid, mid)] += dur
            method_self[mid] += self_dur
            thread_busy[tid] += self_dur
            if st:
                st[-1][2] += dur

    print(f"# parsed records={rec_n} specials={special_n} threads={len(threads)} methods={len(methods)}",
          file=sys.stderr)
    return threads, methods, self_us, total_us, call_count, method_self, method_calls, thread_busy


def main():
    path = sys.argv[1]
    threads, methods, self_us, total_us, call_count, method_self, method_calls, thread_busy = parse(path)

    print("\n========= Top 30 methods by GLOBAL self time (all threads) =========")
    print(f"{'self_ms':>10} {'calls':>8} {'avg_us':>10}  method")
    ranked = sorted(method_self.items(), key=lambda kv: kv[1], reverse=True)[:30]
    for mid, su in ranked:
        c = method_calls[mid]
        avg = su / c if c else 0
        print(f"{su/1000:>10.2f} {c:>8} {avg:>10.2f}  {methods.get(mid, f'mid#{mid}')}")

    print("\n========= Top 20 threads by total self time =========")
    print(f"{'self_ms':>10} {'tid':>5}  thread")
    for tid, busy in sorted(thread_busy.items(), key=lambda kv: kv[1], reverse=True)[:20]:
        print(f"{busy/1000:>10.2f} {tid:>5}  {threads.get(tid, '?')}")

    print("\n========= Top 30 (thread, method) pairs by self time =========")
    print(f"{'self_ms':>10} {'calls':>8} {'avg_us':>10}  thread :: method")
    pairs = sorted(self_us.items(), key=lambda kv: kv[1], reverse=True)[:30]
    for (tid, mid), su in pairs:
        c = call_count[(tid, mid)]
        avg = su / c if c else 0
        print(f"{su/1000:>10.2f} {c:>8} {avg:>10.2f}  {threads.get(tid,'?')} :: {methods.get(mid,'?')}")

    # Per-thread top methods (only top 8 threads)
    print("\n========= Top methods per top-8 busiest threads =========")
    busy_threads = [t for t, _ in sorted(thread_busy.items(), key=lambda kv: kv[1], reverse=True)[:8]]
    by_thread = defaultdict(list)
    for (tid, mid), su in self_us.items():
        by_thread[tid].append((su, mid))
    for tid in busy_threads:
        print(f"\n--- thread {tid} '{threads.get(tid,'?')}' (busy {thread_busy[tid]/1000:.2f} ms) ---")
        top = sorted(by_thread[tid], reverse=True)[:10]
        for su, mid in top:
            c = call_count[(tid, mid)]
            print(f"  {su/1000:>9.2f} ms  ({c:>6} calls)  {methods.get(mid,'?')}")


if __name__ == "__main__":
    main()
