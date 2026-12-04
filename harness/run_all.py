#!/usr/bin/env python3
"""The full Definition-of-Done run, in one command (stack must be up: docker compose up -d).

  1. seed data          5. replay 500 random Idempotency-Keys
  2. worked examples    6. allocation split-shipment test vs greedy, hot-SKU throughput
  3. (chaos) kill -9 replica 1 in the middle of a saga
  4. 5,000 concurrent checkouts across 50 SKUs (~1,200 units); with --chaos, kill -9 replica 1
     when 20% of the carts are done and restart it at 60%
  7. wait for the system to go quiet (holds expire after 5 min), then check every invariant

Usage: python3 harness/run_all.py [--chaos] [--orders 5000]
"""
import argparse
import subprocess
import sys
import time

import lib

PY = sys.executable


def step(title, *args):
    print(f"\n### {title}", flush=True)
    started = time.time()
    code = subprocess.call([PY, *args], cwd=lib.ROOT)
    print(f"### {title}: {'OK' if code == 0 else 'FAILED'} ({time.time() - started:.0f}s)", flush=True)
    return title, code == 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--chaos", action="store_true", help="kill -9 replica 1 during the run")
    ap.add_argument("--orders", type=int, default=5000)
    args = ap.parse_args()

    print("waiting for both replicas and the load balancer to be ready...", flush=True)
    lib.wait_healthy([lib.APP1, lib.APP2] + lib.TARGETS)
    results = [step("seed data", "harness/generate_data.py", "--reset"),
               step("worked examples", "harness/scenarios.py", "--defer-expiry", *(["--chaos"] if args.chaos else []))]
    load = ["harness/load_checkout.py", "--orders", str(args.orders)]
    if args.chaos:
        load += ["--kill-at", "0.2", "--restart-at", "0.6"]
    results.append(step(f"{args.orders} concurrent checkouts" + (" with kill -9" if args.chaos else ""), *load))
    if args.chaos:
        lib.wait_healthy([lib.APP1, lib.APP2] + lib.TARGETS)
    results.append(step("idempotent replay", "harness/replay_idempotency.py", "--count", "500"))
    results.append(step("allocation vs greedy", "harness/allocation_bench.py"))
    results.append(step("hot-SKU queue throughput", "harness/hot_sku_bench.py"))
    results.append(step("hold expiry (worked example)", "harness/scenarios.py", "--finish-expiry"))
    results.append(step("invariants after the system is quiet", "harness/check_invariants.py", "--final", "--wait", "420"))

    print("\n=========== SUMMARY ===========")
    for title, ok in results:
        print(f"  {'PASS' if ok else 'FAIL'}  {title}")
    all_ok = all(ok for _, ok in results)
    print("ALL PASSED" if all_ok else "SOMETHING FAILED")
    return 0 if all_ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
