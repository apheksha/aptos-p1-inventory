#!/usr/bin/env python3
"""The worked examples from the brief, run end to end against the live stack (both replicas).

Usage:
  python3 harness/scenarios.py                 # all examples; waits out the 5-minute hold at the end
  python3 harness/scenarios.py --chaos         # also kill -9 replica 1 mid-saga (needs KILL_CMD/START_CMD)
  python3 harness/scenarios.py --defer-expiry  # start the hold now, check it later with --finish-expiry
"""
import argparse
import json
import os
import threading
import time
import uuid
from datetime import datetime

import lib

SHIP = {"x": 500, "y": 500}  # EX-S7 is 5 km away, EX-W1 10 km, EX-W2 40 km
EXPIRY_FILE = os.path.join(lib.OUT, "expiry_check.json")


def key(prefix):
    return f"{prefix}-{uuid.uuid4().hex[:8]}"


def post(base, path, payload, k, attempts=10):
    """POST until there is a real answer. Retrying is safe: the same Idempotency-Key is reused, so a
    retry can never create a second hold or order. Covers nginx answering 502 while still starting."""
    body = json.dumps(payload)
    status, text = 0, "no answer"
    for _ in range(attempts):
        try:
            status, text, _ = lib.http("POST", base + path, body, {"Idempotency-Key": k})
            if status < 500:
                return status, (json.loads(text) if text else {}), text
        except OSError as e:
            status, text = 0, repr(e)
        time.sleep(0.5)
    return status, {}, text


def stock_at(sku, node):
    _, body = lib.read("/stock/" + sku)
    return next(n for n in body["nodes"] if n["nodeId"] == node)


def wait_order(order_id, timeout=45):
    deadline = time.time() + timeout
    while True:
        _, o = lib.read("/orders/" + order_id)
        if o["status"] in lib.TERMINAL or time.time() > deadline:
            return o
        time.sleep(0.5)


def provider_status(ref):
    status, body = lib.get_json(lib.PAYMENT_URL + "/charges/" + ref)
    return body["status"] if status == 200 else "NOT_FOUND"


def hold_and_expiry_start(report):
    s, body, _ = post(lib.TARGETS[0], "/reservations", {"lines": [{"sku": "EX-HOLD", "qty": 3}], "shipTo": SHIP},
                      key("hold"))
    n = stock_at("EX-HOLD", "EX-W1")
    report.check("hold: immediately 7 available and 3 reserved", s == 201 and n["available"] == 7 and n["reserved"] == 3,
                 f"status {s}, available {n['available']}, reserved {n['reserved']}")
    return body.get("expiresAt")


def hold_and_expiry_finish(report, expires_at):
    if not expires_at:
        report.check("hold: after expiry 10 available and 0 reserved", False, "the hold was never created")
        return
    expires = datetime.strptime(expires_at[:19], "%Y-%m-%dT%H:%M:%S").timestamp() - time.timezone
    wait = max(0, expires - time.time()) + 3
    print(f"  waiting {wait:.0f}s for the hold to expire (nobody calls an API)...", flush=True)
    time.sleep(wait)
    n = stock_at("EX-HOLD", "EX-W1")
    report.check("hold: after expiry 10 available and 0 reserved", n["available"] == 10 and n["reserved"] == 0,
                 f"available {n['available']}, reserved {n['reserved']}")


def last_unit_race(report):
    barrier = threading.Barrier(2)
    results = {}

    def buy(name, base):
        barrier.wait()
        results[name] = post(base, "/checkout", {"lines": [{"sku": "EX-LAST", "qty": 1}], "shipTo": SHIP,
                                                 "paymentToken": "tok_success"}, key("last"))

    threads = [threading.Thread(target=buy, args=(n, b)) for n, b in (("r1", lib.APP1), ("r2", lib.APP2))]
    [t.start() for t in threads]
    [t.join() for t in threads]
    codes = sorted(r[0] for r in results.values())
    loser = next((r[1] for r in results.values() if r[0] == 409), {})
    n = stock_at("EX-LAST", "EX-W1")
    report.check("last unit: one 201, one 409 OUT_OF_STOCK, sold = 1",
                 codes == [201, 409] and loser.get("error") == "OUT_OF_STOCK" and n["sold"] == 1,
                 f"codes {codes}, sold {n['sold']}")


def payment_declined(report):
    before = stock_at("EX-DECL", "EX-W1")
    _, hold, _ = post(lib.APP1, "/reservations", {"lines": [{"sku": "EX-DECL", "qty": 2}], "shipTo": SHIP}, key("decl-r"))
    s, body, _ = post(lib.APP2, "/checkout", {"reservationId": hold["reservationId"], "paymentToken": "tok_decline"},
                      key("decl"))
    after = stock_at("EX-DECL", "EX-W1")
    _, res = lib.read("/reservations/" + hold["reservationId"])
    report.check("declined: 402 PAYMENT_DECLINED, hold released, stock back to its prior level",
                 s == 402 and body.get("status") == "PAYMENT_DECLINED" and res["status"] == "RELEASED"
                 and after == before, f"status {s}, reservation {res['status']}, before {before}, after {after}")


def payment_unknown(report):
    def run(token):
        s, body, _ = post(lib.TARGETS[0], "/checkout", {"lines": [{"sku": "EX-UNK", "qty": 1}], "shipTo": SHIP,
                                                        "paymentToken": token}, key("unk"))
        held = stock_at("EX-UNK", "EX-W1")["reserved"]
        final = wait_order(body["orderId"]) if s == 202 else {}
        return s, body, held, final

    s, body, held, final = run("tok_timeout_charged")
    report.check("unknown (provider did charge): 202 PAYMENT_UNKNOWN, stock kept, then CONFIRMED",
                 s == 202 and body.get("status") == "PAYMENT_UNKNOWN" and held >= 1 and final.get("status") == "CONFIRMED"
                 and provider_status(body["orderId"]) == "CHARGED", f"status {s}, held {held}, final {final.get('status')}")

    s, body, held, final = run("tok_timeout_not_charged")
    report.check("unknown (provider did not charge): voided, released, PAYMENT_FAILED",
                 s == 202 and held >= 1 and final.get("status") == "PAYMENT_FAILED"
                 and provider_status(body["orderId"]) == "VOIDED", f"status {s}, final {final.get('status')}")

    s, body, held, final = run("tok_timeout_late_charge")
    time.sleep(4.5)  # let the late charge arrive (or be rejected because we voided first)
    provider = provider_status(body["orderId"])
    consistent = (final.get("status") == "CONFIRMED") == (provider == "CHARGED")
    report.check("unknown (charge lands late): order and provider agree", s == 202 and consistent,
                 f"order {final.get('status')}, provider {provider}")
    report.check("unknown: nothing left reserved afterwards", stock_at("EX-UNK", "EX-W1")["reserved"] == 0)


def fewest_shipments(report):
    lines = [{"sku": "EX-A", "qty": 1}, {"sku": "EX-B", "qty": 1}, {"sku": "EX-C", "qty": 1}]
    _, text, _ = lib.http("POST", lib.TARGETS[0] + "/allocations/plan", json.dumps({"lines": lines, "shipTo": SHIP}))
    plan = json.loads(text)
    _, text, _ = lib.http("POST", lib.TARGETS[0] + "/allocations/plan",
                          json.dumps({"lines": lines, "shipTo": SHIP, "strategy": "greedy"}))
    greedy = json.loads(text)
    report.check("fewest shipments: everything from W2; greedy would use W1 + S7",
                 plan["nodes"] == ["EX-W2"] and sorted(greedy["nodes"]) == ["EX-S7", "EX-W1"],
                 f"engine {plan['nodes']}, greedy {greedy['nodes']}")
    s, hold, _ = post(lib.APP1, "/reservations", {"lines": lines, "shipTo": SHIP}, key("few"))
    _, res = lib.read("/reservations/" + hold["reservationId"])
    why = res["allocation"]["chosen"][0]["why"]
    report.check("explanation API says why this node", s == 201 and hold["shipments"] == 1 and "one shipment" in why,
                 why)


def safety_stock(report):
    s, body, _ = post(lib.TARGETS[0], "/reservations", {"lines": [{"sku": "EX-SAFE", "qty": 2}],
                                                        "shipTo": {"x": 505, "y": 500}}, key("safe"))
    nodes = {line["nodeId"] for line in body.get("lines", [])}
    report.check("safety stock: S7 (3 on hand, 2 safety) is not used for 2 units", s == 201 and nodes == {"EX-W1"},
                 f"status {s}, nodes {nodes}")


def idempotent_replay(report):
    k = key("k-77")
    payload = {"lines": [{"sku": "EX-IDEM", "qty": 1}], "shipTo": SHIP, "paymentToken": "tok_slow_success"}
    barrier = threading.Barrier(2)
    results = []

    def send(base):
        barrier.wait()
        results.append(post(base, "/checkout", payload, k))

    threads = [threading.Thread(target=send, args=(b,)) for b in (lib.APP1, lib.APP2)]
    [t.start() for t in threads]
    [t.join() for t in threads]
    count = lib.scalar(f"SELECT count(*) FROM orders WHERE idempotency_key = '{k}'")
    report.check("replay while the first call is running: same order id and status, one order",
                 results[0][2] == results[1][2] and results[0][0] == results[1][0] == 201 and count == "1",
                 f"statuses {[r[0] for r in results]}, orders {count}")


def crash_mid_saga(report):
    k = key("crash")
    body = json.dumps({"lines": [{"sku": "EX-CRASH", "qty": 1}], "shipTo": SHIP, "paymentToken": "tok_slow_success"})
    first = {}

    def call_replica1():
        try:
            first["result"] = lib.http("POST", lib.APP1 + "/checkout", body, {"Idempotency-Key": k}, timeout=30)
        except OSError as e:
            first["result"] = ("connection lost", repr(e))

    t = threading.Thread(target=call_replica1)
    t.start()
    time.sleep(0.6)  # the provider has charged; replica 1 is waiting for its answer
    lib.run_cmd(lib.KILL_CMD)
    t.join()
    started = time.time()
    status, text, _ = lib.post_with_retry("/checkout", body, k, targets=[lib.APP2])
    took = time.time() - started
    order = json.loads(text) if status == 201 else {}
    _, detail = lib.get_json(lib.APP2 + "/orders/" + order.get("orderId", "x")) if order else (0, {})
    finisher = next((e["replica"] for e in detail.get("history", []) if e["status"] == "CONFIRMED"), None) if detail else None
    report.check("crash after payment, before allocation: replica 2 finishes the saga",
                 status == 201 and finisher is not None and not finisher.startswith("app1"),
                 f"first call: {str(first.get('result'))[:60]}; retry {status} after {took:.1f}s, confirmed by {finisher}")
    report.check("crash: charged exactly once, nothing left reserved",
                 provider_status(order.get("orderId", "x")) == "CHARGED" and stock_at("EX-CRASH", "EX-W1")["reserved"] == 0
                 and stock_at("EX-CRASH", "EX-W1")["sold"] == 1)
    lib.run_cmd(lib.START_CMD)
    lib.wait_healthy([lib.APP1])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--chaos", action="store_true", help="include the kill -9 mid-saga example")
    ap.add_argument("--defer-expiry", action="store_true", help="start the hold, check it later")
    ap.add_argument("--finish-expiry", action="store_true", help="only check a hold started with --defer-expiry")
    args = ap.parse_args()

    report = lib.Report("worked examples")
    if args.finish_expiry:
        with open(EXPIRY_FILE) as f:
            hold_and_expiry_finish(report, json.load(f)["expiresAt"])
        return 0 if report.summary() else 1

    expires_at = hold_and_expiry_start(report)
    for scenario in (last_unit_race, payment_declined, payment_unknown, fewest_shipments, safety_stock, idempotent_replay):
        scenario(report)
    if args.chaos:
        crash_mid_saga(report)
    if args.defer_expiry:
        with open(EXPIRY_FILE, "w") as f:
            json.dump({"expiresAt": expires_at}, f)
        print("  hold expiry will be checked later (--finish-expiry)")
    else:
        hold_and_expiry_finish(report, expires_at)
    return 0 if report.summary() else 1


if __name__ == "__main__":
    raise SystemExit(main())
