#!/usr/bin/env python3
"""Seeds nodes, SKUs and stock, and writes out/initial_stock.tsv (what the invariant checker
compares against).

Data sets:
  FS-01..FS-50   flash-sale SKUs: 24 online-sellable units each (1,200 in total), spread over
                 2 warehouses and 4 stores; stores keep 1 unit of safety stock; marked hot, so
                 they go through the per-SKU batching queue
  AL-01..AL-30   allocation test set: each warehouse carries ~70% of them, each store a few,
                 so nearest-node-per-line splits orders that one node could ship
  EX-*           the worked examples from the brief, on nodes far from everything else

Usage: python3 harness/generate_data.py --reset [--seed 7]
"""
import argparse
import os
import random

import lib

WAREHOUSES = {"W1": (10, 10), "W2": (90, 10), "W3": (50, 50), "W4": (10, 90), "W5": (90, 90)}
# Worked-example nodes. Customers for examples ship to (500, 500): W1 is 10 km away, S7 5 km, W2 40 km.
EXAMPLE_NODES = {"EX-W1": ("WAREHOUSE", 510, 500), "EX-S7": ("STORE", 505, 500), "EX-W2": ("WAREHOUSE", 540, 500)}
EXAMPLE_STOCK = [
    # sku, node, on_hand, safety
    ("EX-A", "EX-W1", 5, 0), ("EX-B", "EX-W1", 5, 0), ("EX-C", "EX-S7", 5, 0),
    ("EX-A", "EX-W2", 5, 0), ("EX-B", "EX-W2", 5, 0), ("EX-C", "EX-W2", 5, 0),
    ("EX-HOLD", "EX-W1", 10, 0),
    ("EX-LAST", "EX-W1", 1, 0),
    ("EX-DECL", "EX-W1", 5, 0),
    ("EX-UNK", "EX-W1", 20, 0),
    ("EX-SAFE", "EX-S7", 3, 2), ("EX-SAFE", "EX-W1", 5, 0),
    ("EX-CRASH", "EX-W1", 10, 0),
    ("EX-IDEM", "EX-W1", 10, 0),
]
TABLES = "order_events, shipment_lines, orders, reservation_lines, reservations, idempotency_keys, stock, skus, nodes"


def build(seed):
    rnd = random.Random(seed)
    nodes = [(nid, "WAREHOUSE", x, y) for nid, (x, y) in WAREHOUSES.items()]
    stores = [f"S{i:03d}" for i in range(1, 201)]
    nodes += [(s, "STORE", round(rnd.uniform(0, 100), 2), round(rnd.uniform(0, 100), 2)) for s in stores]
    nodes += [(nid, kind, x, y) for nid, (kind, x, y) in EXAMPLE_NODES.items()]

    skus, stock = [], []
    for i in range(1, 51):
        sku = f"FS-{i:02d}"
        skus.append((sku, rnd.choice([1999, 2999, 4999, 7999, 12999]), "true"))
        w1, w2 = rnd.sample(sorted(WAREHOUSES), 2)
        stock += [(sku, w1, 8, 0), (sku, w2, 6, 0)]
        for store, sellable in zip(rnd.sample(stores, 4), (3, 3, 2, 2)):  # 8 + 6 + 10 = 24 sellable
            stock.append((sku, store, sellable + 1, 1))

    al_skus = [f"AL-{i:02d}" for i in range(1, 31)]
    for sku in al_skus:
        skus.append((sku, 1000, "false"))
    for w in WAREHOUSES:
        for sku in al_skus:
            if rnd.random() < 0.7:
                stock.append((sku, w, 50, 0))
    for store in stores:
        for sku in rnd.sample(al_skus, rnd.randint(3, 6)):
            stock.append((sku, store, rnd.randint(3, 8), 1))

    for sku in sorted({s for s, _, _, _ in EXAMPLE_STOCK}):
        skus.append((sku, 1250, "false"))
    stock += EXAMPLE_STOCK
    return nodes, skus, stock


def values(rows):
    def lit(v):
        if isinstance(v, (int, float)) or v in ("true", "false"):
            return str(v)
        return "'" + str(v).replace("'", "''") + "'"
    return ",\n".join("(" + ", ".join(lit(v) for v in row) + ")" for row in rows)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--reset", action="store_true", help="delete all existing data first")
    args = ap.parse_args()

    nodes, skus, stock = build(args.seed)
    sql = "BEGIN;\n"
    if args.reset:
        sql += f"TRUNCATE {TABLES} RESTART IDENTITY CASCADE;\n"
    sql += f"INSERT INTO nodes (id, kind, x_km, y_km) VALUES\n{values(nodes)};\n"
    sql += f"INSERT INTO skus (sku, price_minor, hot) VALUES\n{values(skus)};\n"
    sql += f"INSERT INTO stock (sku, node_id, on_hand, safety_stock) VALUES\n{values(stock)};\n"
    sql += "COMMIT;\n"
    lib.psql_script(sql)
    if args.reset:
        lib.http("POST", lib.PAYMENT_URL + "/reset", "{}")

    with open(os.path.join(lib.OUT, "initial_stock.tsv"), "w") as f:
        for sku, node, on_hand, safety in stock:
            f.write(f"{sku}\t{node}\t{on_hand}\t{safety}\n")
    fs_sellable = sum(max(o - s, 0) for sku, _, o, s in stock if sku.startswith("FS-"))
    print(f"seeded {len(nodes)} nodes, {len(skus)} skus, {len(stock)} stock rows; "
          f"flash-sale sellable units: {fs_sellable}")


if __name__ == "__main__":
    main()
