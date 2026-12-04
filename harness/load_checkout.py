#!/usr/bin/env python3
"""Fires concurrent checkouts at the flash-sale SKUs (default 5,000 at concurrency 200).

Mix: 70% one-step POST /checkout, 20% reserve-then-checkout, 10% abandoned carts (reserve only;
the hold must expire by itself). Payment token "tok_random": 80% success, 15% decline, 5% timeout.
Every write and its final response is saved to out/writes.jsonl for replay_idempotency.py.

Usage: python3 harness/load_checkout.py [--orders 5000] [--concurrency 200]
                                        [--kill-at 0.2 --restart-at 0.6]
--kill-at / --restart-at are fractions of the carts done, so the kill always lands mid-load,
however fast the machine is.
"""
import argparse
import json
import os
import random
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

import lib

FS_SKUS = [f"FS-{i:02d}" for i in range(1, 51)]


def make_cart(rnd):
    skus = rnd.sample(FS_SKUS, rnd.choice([1, 1, 2, 3]))
    lines = [{"sku": s, "qty": 2 if rnd.random() < 0.2 else 1} for s in skus]
    return lines, {"x": round(rnd.uniform(0, 100), 1), "y": round(rnd.uniform(0, 100), 1)}


def one_order(i, run_id, seed, sink, lock, progress):
    rnd = random.Random(f"{seed}:{i}")
    lines, ship_to = make_cart(rnd)
    flow = rnd.random()
    key = f"{run_id}-{i}"
    records = []

    def write(path, payload, k):
        body = json.dumps(payload)
        t0 = time.time()
        status, text, attempts = lib.post_with_retry(path, body, k)
        records.append({"endpoint": path, "key": k, "body": body, "status": status, "response": text,
                        "attempts": attempts, "ms": round((time.time() - t0) * 1000, 1)})
        return status, text

    if flow < 0.30:  # reserve first: abandoned (10%) or two-step checkout (20%)
        status, text = write("/reservations", {"lines": lines, "shipTo": ship_to}, key + "-r")
        if status == 201 and flow >= 0.10:
            rid = json.loads(text)["reservationId"]
            write("/checkout", {"reservationId": rid, "paymentToken": "tok_random"}, key)
    else:
        write("/checkout", {"lines": lines, "shipTo": ship_to, "paymentToken": "tok_random"}, key)
    with lock:
        for r in records:
            sink.write(json.dumps(r) + "\n")
        progress[0] += 1
    return records


def chaos(kill_at, restart_at, total, progress, finished, t0):
    """Kills replica 1 once kill_at of the carts are done, restarts it at restart_at (or when the load ends)."""
    def wait_for(fraction):
        while progress[0] < fraction * total and not finished.is_set():
            time.sleep(0.02)

    wait_for(kill_at)
    print(f"  [chaos] {progress[0]}/{total} carts done, t={time.time() - t0:.1f}s: kill -9 replica 1", flush=True)
    lib.run_cmd(lib.KILL_CMD)
    if restart_at is not None:
        wait_for(restart_at)
        print(f"  [chaos] {progress[0]}/{total} carts done, t={time.time() - t0:.1f}s: restart replica 1", flush=True)
        lib.run_cmd(lib.START_CMD)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--orders", type=int, default=5000)
    ap.add_argument("--concurrency", type=int, default=200)
    ap.add_argument("--seed", type=int, default=11)
    ap.add_argument("--kill-at", type=float, default=None, help="fraction of carts done when replica 1 is killed")
    ap.add_argument("--restart-at", type=float, default=None, help="fraction of carts done when it is started again")
    args = ap.parse_args()

    run_id = "load-" + uuid.uuid4().hex[:8]
    path = os.path.join(lib.OUT, "writes.jsonl")
    lock = threading.Lock()
    progress = [0]
    finished = threading.Event()
    t0 = time.time()
    chaos_thread = None
    if args.kill_at is not None:
        chaos_thread = threading.Thread(target=chaos, args=(args.kill_at, args.restart_at, args.orders,
                                                            progress, finished, t0), daemon=True)
        chaos_thread.start()
    all_records = []
    with open(path, "w") as sink, ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        futures = [pool.submit(one_order, i, run_id, args.seed, sink, lock, progress) for i in range(args.orders)]
        for f in futures:
            all_records.extend(f.result())
    elapsed = time.time() - t0
    finished.set()
    if chaos_thread is not None:
        chaos_thread.join()  # always leave the stack as we found it (replica 1 restarted)

    counts = {}
    for r in all_records:
        k = (r["endpoint"], r["status"])
        counts[k] = counts.get(k, 0) + 1
    ms = [r["ms"] for r in all_records]
    retried = sum(1 for r in all_records if r["attempts"] > 1)
    failed = sum(1 for r in all_records if r["status"] == 0 or r["status"] >= 500)
    print(f"load: {args.orders} carts, {len(all_records)} writes in {elapsed:.1f}s "
          f"({len(all_records) / elapsed:.0f} writes/s); p50 {lib.percentile(ms, 50):.0f} ms, "
          f"p95 {lib.percentile(ms, 95):.0f} ms, p99 {lib.percentile(ms, 99):.0f} ms")
    for (endpoint, status), n in sorted(counts.items()):
        print(f"  {endpoint:<14} {status}: {n}")
    print(f"  writes that needed a client retry: {retried}; writes with no final answer: {failed}")
    print(f"  saved to {path}")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
