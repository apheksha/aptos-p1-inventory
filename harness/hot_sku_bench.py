#!/usr/bin/env python3
"""Hot-SKU handling: measured throughput, normal path vs hot-SKU queue.

Creates two identical SKUs on the same warehouse, one normal and one marked hot, with enough
stock for every request. Then sends the same burst of single-unit reservations at each
(after a warm-up burst) and compares requests per second and latency. Every request should
get 201 and the reserved count must match exactly.

Usage: python3 harness/hot_sku_bench.py [--requests 1500] [--concurrency 100]
"""
import argparse
import json
import os
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

import lib


def burst(sku, n, concurrency):
    def one(i):
        body = json.dumps({"lines": [{"sku": sku, "qty": 1}],
                           "shipTo": {"x": 50 + (i % 10), "y": 50}})
        t0 = time.time()
        status, _, _ = lib.post_with_retry("/reservations", body, f"{sku}-{i}")
        return status, (time.time() - t0) * 1000

    t0 = time.time()
    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        results = list(pool.map(one, range(n)))
    elapsed = time.time() - t0
    ms = [r[1] for r in results]
    ok = sum(1 for r in results if r[0] == 201)
    return {"ok": ok, "rps": n / elapsed, "p50": lib.percentile(ms, 50), "p95": lib.percentile(ms, 95)}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--requests", type=int, default=1500)
    ap.add_argument("--concurrency", type=int, default=100)
    args = ap.parse_args()

    run = uuid.uuid4().hex[:6].upper()
    warm, cold, hot = f"HB-{run}-WARM", f"HB-{run}-NORMAL", f"HB-{run}-HOT"
    n = args.requests
    lib.psql_script(f"""
        INSERT INTO skus (sku, price_minor, hot) VALUES ('{warm}', 1000, false), ('{cold}', 1000, false), ('{hot}', 1000, true);
        INSERT INTO stock (sku, node_id, on_hand, safety_stock) VALUES
            ('{warm}', 'W3', {n}, 0), ('{cold}', 'W3', {n}, 0), ('{hot}', 'W3', {n}, 0);""")
    with open(os.path.join(lib.OUT, "initial_stock.tsv"), "a") as f:  # so the invariant checker knows them
        for sku in (warm, cold, hot):
            f.write(f"{sku}\tW3\t{n}\t0\n")
    print("  waiting 6 s for the replicas to re-read the hot SKU list...", flush=True)
    time.sleep(6)

    burst(warm, min(n, 300), args.concurrency)  # JIT and connection-pool warm-up
    normal = burst(cold, n, args.concurrency)
    queued = burst(hot, n, args.concurrency)
    stats = [lib.get_json(base + "/stats/hot-sku-queue")[1] for base in (lib.APP1, lib.APP2)]

    print(f"  {n} single-unit reservations on one SKU, concurrency {args.concurrency}:")
    print(f"    normal path   : {normal['rps']:7.0f} req/s   p50 {normal['p50']:6.0f} ms   p95 {normal['p95']:6.0f} ms")
    print(f"    hot-SKU queue : {queued['rps']:7.0f} req/s   p50 {queued['p50']:6.0f} ms   p95 {queued['p95']:6.0f} ms")
    print(f"    throughput gain: {queued['rps'] / normal['rps']:.2f}x   batching per replica: "
          + ", ".join(f"avg {s['averageBatch']} / max {s['largestBatch']}" for s in stats))

    report = lib.Report("hot-SKU queue")
    reserved = {sku: int(lib.scalar(f"SELECT reserved FROM stock WHERE sku = '{sku}'")) for sku in (cold, hot)}
    report.check("every reservation succeeded on both paths", normal["ok"] == n and queued["ok"] == n,
                 f"normal {normal['ok']}/{n}, hot {queued['ok']}/{n}")
    report.check("reserved count is exact on both SKUs", reserved[cold] == n and reserved[hot] == n, str(reserved))
    report.check("requests were actually batched", max(s["largestBatch"] for s in stats) > 1,
                 f"largest batch {max(s['largestBatch'] for s in stats)}")
    return 0 if report.summary() else 1


if __name__ == "__main__":
    raise SystemExit(main())
