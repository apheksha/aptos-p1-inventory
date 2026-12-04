#!/usr/bin/env python3
"""Invariant checker. Reads the database and the payment provider's ledger directly
(it does not trust the app's own API) and compares against out/initial_stock.tsv.

  1. For every SKU and node: sold + reserved + available = initial, where sold comes from the
     shipment ledger and reserved from the live holds (not just the stock counters).
  2. No node below safety stock; no shipment from a node without stock.
  3. Confirmed orders shipped exactly their reserved units; other orders shipped nothing.
  4. Money: the provider's successful charges are exactly the confirmed orders, amount for amount.
  5. At most one order per Idempotency-Key.
  With --final (system quiet): nothing reserved, no unfinished saga, no open idempotency key.

Usage: python3 harness/check_invariants.py [--final] [--wait SECONDS]
"""
import argparse
import os
import time

import lib


def unfinished_counts():
    reserved = int(lib.scalar("SELECT COALESCE(SUM(reserved), 0) FROM stock"))
    open_orders = int(lib.scalar("SELECT count(*) FROM orders WHERE status IN "
                                 "('CREATED','PAYMENT_PENDING','PAYMENT_UNKNOWN','PAID')"))
    return reserved, open_orders


def wait_quiet(seconds):
    deadline = time.time() + seconds
    while True:
        reserved, open_orders = unfinished_counts()
        if reserved == 0 and open_orders == 0:
            return True
        if time.time() > deadline:
            return False
        print(f"  waiting: {reserved} units reserved, {open_orders} sagas unfinished", flush=True)
        time.sleep(15)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--final", action="store_true", help="also require that nothing is in flight")
    ap.add_argument("--wait", type=int, default=0, help="seconds to wait for the system to go quiet first")
    args = ap.parse_args()

    if args.wait:
        wait_quiet(args.wait)

    report = lib.Report("invariants")
    initial = {}
    with open(os.path.join(lib.OUT, "initial_stock.tsv")) as f:
        for line in f:
            sku, node, on_hand, safety = line.rstrip("\n").split("\t")
            initial[(sku, node)] = (int(on_hand), int(safety))

    rows = lib.psql("""
        SELECT s.sku, s.node_id, s.on_hand, s.safety_stock, s.reserved, s.sold,
               COALESCE(h.qty, 0), COALESCE(sh.qty, 0)
        FROM stock s
        LEFT JOIN (SELECT l.sku, l.node_id, SUM(l.qty) AS qty FROM reservation_lines l
                   JOIN reservations r ON r.id = l.reservation_id
                   WHERE r.status IN ('HELD', 'CHECKOUT') GROUP BY l.sku, l.node_id) h
               ON h.sku = s.sku AND h.node_id = s.node_id
        LEFT JOIN (SELECT sku, node_id, SUM(qty) AS qty FROM shipment_lines GROUP BY sku, node_id) sh
               ON sh.sku = s.sku AND sh.node_id = s.node_id""")
    conservation, counters, safety_breach = [], [], []
    for sku, node, on_hand, safety, reserved, sold, holds, shipped in rows:
        on_hand, safety, reserved, sold, holds, shipped = map(int, (on_hand, safety, reserved, sold, holds, shipped))
        init_on_hand, init_safety = initial.get((sku, node), (None, None))
        available = on_hand - reserved - sold
        if init_on_hand is None or shipped + holds + available != init_on_hand:
            conservation.append(f"{sku}@{node}: sold {shipped} + reserved {holds} + available {available} != initial {init_on_hand}")
        if reserved != holds or sold != shipped:
            counters.append(f"{sku}@{node}: counters reserved={reserved} sold={sold}, ledgers {holds}/{shipped}")
        if reserved + sold > max(on_hand - safety, 0):
            safety_breach.append(f"{sku}@{node}: reserved {reserved} + sold {sold} > on_hand {on_hand} - safety {safety}")
    report.check(f"sold + reserved + available = initial for all {len(rows)} (sku, node) rows", not conservation,
                 "; ".join(conservation[:5]))
    report.check("stock counters match the reservation and shipment ledgers", not counters, "; ".join(counters[:5]))
    report.check("no node below safety stock, nothing allocated without stock", not safety_breach,
                 "; ".join(safety_breach[:5]))
    report.check("every seeded stock row still present", len(rows) == len(initial), f"{len(rows)} vs {len(initial)}")

    bad_orders = lib.psql("""
        SELECT o.id, o.status, COALESCE(sh.qty, 0), rl.qty FROM orders o
        LEFT JOIN (SELECT order_id, SUM(qty) AS qty FROM shipment_lines GROUP BY order_id) sh ON sh.order_id = o.id
        JOIN (SELECT reservation_id, SUM(qty) AS qty FROM reservation_lines GROUP BY reservation_id) rl
             ON rl.reservation_id = o.reservation_id
        WHERE (o.status = 'CONFIRMED' AND COALESCE(sh.qty, 0) <> rl.qty)
           OR (o.status <> 'CONFIRMED' AND sh.qty IS NOT NULL)""")
    report.check("confirmed orders shipped exactly what they reserved; others shipped nothing", not bad_orders,
                 str(bad_orders[:3]))

    status, charges = lib.get_json(lib.PAYMENT_URL + "/charges")
    charged = {c["ref"]: int(c["amountMinor"]) for c in charges if c["status"] == "CHARGED"}
    orders = {r[0]: (r[1], int(r[2])) for r in lib.psql("SELECT id, status, amount_minor FROM orders")}
    confirmed = {oid: amt for oid, (st, amt) in orders.items() if st == "CONFIRMED"}
    in_flight = {oid for oid, (st, _) in orders.items() if st in lib.UNFINISHED}
    charged_not_confirmed = [r for r in charged if r not in confirmed and not (r in in_flight and not args.final)]
    confirmed_not_charged = [o for o in confirmed if o not in charged]
    wrong_amount = [o for o in confirmed if o in charged and charged[o] != confirmed[o]]
    report.check("every successful charge belongs to a confirmed order", not charged_not_confirmed,
                 f"{len(charged_not_confirmed)}: {charged_not_confirmed[:3]}")
    report.check("every confirmed order was charged, for exactly its amount", not confirmed_not_charged and not wrong_amount,
                 f"uncharged {confirmed_not_charged[:3]}, wrong amount {wrong_amount[:3]}")

    dup = lib.scalar("SELECT count(*) - count(DISTINCT idempotency_key) FROM orders")
    report.check("at most one order per Idempotency-Key", dup == "0", f"{dup} duplicates")

    reserved, open_orders = unfinished_counts()
    if args.final:
        report.check("nothing reserved", reserved == 0, f"{reserved} units still reserved")
        report.check("no unfinished sagas", open_orders == 0, f"{open_orders} unfinished")
        open_keys = lib.scalar("SELECT count(*) FROM idempotency_keys WHERE status <> 'COMPLETED'")
        report.check("every Idempotency-Key has a stored response", open_keys == "0", f"{open_keys} open")

    by_status = lib.psql("SELECT status, count(*), COALESCE(SUM(amount_minor), 0) FROM orders GROUP BY status ORDER BY status")
    sold = lib.scalar("SELECT COALESCE(SUM(qty), 0) FROM shipment_lines")
    print("  orders: " + ", ".join(f"{s}={n}" for s, n, _ in by_status)
          + f" | units sold {sold} | charged {sum(charged.values()) / 100:.2f} | reserved now {reserved}")
    return 0 if report.summary() else 1


if __name__ == "__main__":
    raise SystemExit(main())
