#!/usr/bin/env python3
"""Replays random writes from out/writes.jsonl with the same Idempotency-Key and body.
Every replay must return the identical status and body, and no new order or reservation may appear.

Usage: python3 harness/replay_idempotency.py [--count 500]
"""
import argparse
import json
import os
import random
from concurrent.futures import ThreadPoolExecutor

import lib


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--count", type=int, default=500)
    ap.add_argument("--seed", type=int, default=5)
    args = ap.parse_args()

    with open(os.path.join(lib.OUT, "writes.jsonl")) as f:
        records = [json.loads(line) for line in f]
    answered = [r for r in records if 200 <= r["status"] < 500]
    sample = random.Random(args.seed).sample(answered, min(args.count, len(answered)))

    orders_before = lib.scalar("SELECT count(*) FROM orders")
    reservations_before = lib.scalar("SELECT count(*) FROM reservations")

    def replay(r):
        status, text, _ = lib.post_with_retry(r["endpoint"], r["body"], r["key"])
        return r, status, text

    with ThreadPoolExecutor(max_workers=50) as pool:
        results = list(pool.map(replay, sample))

    report = lib.Report("idempotent replay")
    mismatches = [(r["key"], r["status"], s) for r, s, t in results if s != r["status"] or t != r["response"]]
    report.check(f"{len(sample)} replays return identical status and body", not mismatches,
                 f"{len(mismatches)} differ, e.g. {mismatches[:3]}" if mismatches else "")
    orders_after = lib.scalar("SELECT count(*) FROM orders")
    reservations_after = lib.scalar("SELECT count(*) FROM reservations")
    report.check("no new orders", orders_after == orders_before, f"{orders_before} -> {orders_after}")
    report.check("no new reservations", reservations_after == reservations_before,
                 f"{reservations_before} -> {reservations_after}")
    return 0 if report.summary() else 1


if __name__ == "__main__":
    raise SystemExit(main())
