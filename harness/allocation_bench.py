#!/usr/bin/env python3
"""Split-shipment test set: engine allocation vs the greedy "nearest node per line" baseline.

The greedy baseline is computed HERE, independently of the app, from the same stock rows.
The engine answer comes from POST /allocations/plan (a dry run that holds nothing).

Usage: python3 harness/allocation_bench.py [--orders 300]
"""
import argparse
import json
import math
import random
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor

import lib

AL_SKUS = [f"AL-{i:02d}" for i in range(1, 31)]


def load_stock():
    nodes = {r[0]: (float(r[1]), float(r[2])) for r in lib.psql("SELECT id, x_km, y_km FROM nodes")}
    usable = defaultdict(dict)  # node -> sku -> units sellable online
    for sku, node, u in lib.psql("SELECT sku, node_id, on_hand - reserved - sold - safety_stock FROM stock "
                                 "WHERE sku LIKE 'AL-%' AND on_hand - reserved - sold - safety_stock > 0"):
        usable[node][sku] = int(u)
    return nodes, usable


def greedy(lines, ship_to, nodes, usable):
    """Nearest node per line; a line is split only when that node runs out."""
    dist = {n: math.hypot(nodes[n][0] - ship_to["x"], nodes[n][1] - ship_to["y"]) for n in usable}
    order = sorted(usable, key=lambda n: (dist[n], n))
    used = set()
    for line in sorted(lines, key=lambda l: l["sku"]):
        need = line["qty"]
        for n in order:
            if need == 0:
                break
            take = min(usable[n].get(line["sku"], 0), need)
            if take > 0:
                used.add(n)
                need -= take
        if need > 0:
            return None
    return len(used), sum(dist[n] for n in used)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--orders", type=int, default=300)
    ap.add_argument("--seed", type=int, default=3)
    args = ap.parse_args()

    nodes, usable = load_stock()
    rnd = random.Random(args.seed)
    cases = []
    for _ in range(args.orders):
        skus = rnd.sample(AL_SKUS, rnd.randint(2, 4))
        cases.append(([{"sku": s, "qty": 1} for s in skus],
                      {"x": round(rnd.uniform(0, 100), 1), "y": round(rnd.uniform(0, 100), 1)}))

    def engine(case):
        lines, ship_to = case
        status, text, _ = lib.http("POST", lib.TARGETS[0] + "/allocations/plan",
                                   json.dumps({"lines": lines, "shipTo": ship_to}))
        return json.loads(text) if status == 200 else {"feasible": False, "error": text}

    with ThreadPoolExecutor(max_workers=20) as pool:
        answers = list(pool.map(engine, cases))

    report = lib.Report("allocation vs greedy")
    g_split = e_split = g_ship = e_ship = worse = infeasible = 0
    g_km = e_km = 0.0
    for (lines, ship_to), a in zip(cases, answers):
        g = greedy(lines, ship_to, nodes, usable)
        if g is None or not a.get("feasible"):
            infeasible += 1
            continue
        g_split += g[0] > 1
        e_split += a["shipments"] > 1
        g_ship += g[0]
        e_ship += a["shipments"]
        g_km += g[1]
        e_km += a["distanceKm"]
        worse += a["shipments"] > g[0]
    n = len(cases) - infeasible
    g_rate, e_rate = g_split / n, e_split / n
    print(f"  {n} orders | greedy baseline: split rate {g_rate:.1%}, {g_ship / n:.2f} shipments/order, "
          f"{g_km / n:.1f} km/order")
    print(f"  {'':{len(str(n))}}        | engine:          split rate {e_rate:.1%}, {e_ship / n:.2f} shipments/order, "
          f"{e_km / n:.1f} km/order")
    report.check("every test order was allocatable", infeasible == 0, f"{infeasible} not")
    report.check("engine never uses more shipments than greedy on any order", worse == 0, f"{worse} orders worse")
    report.check("split rate at or below greedy baseline (Level 1)", e_rate <= g_rate, f"{e_rate:.1%} <= {g_rate:.1%}")
    report.check("split rate strictly below greedy baseline (Level 2)", e_rate < g_rate, f"{e_rate:.1%} < {g_rate:.1%}")

    # The worked example from the brief.
    status, text, _ = lib.http("POST", lib.TARGETS[0] + "/allocations/plan", json.dumps(
        {"lines": [{"sku": "EX-A", "qty": 1}, {"sku": "EX-B", "qty": 1}, {"sku": "EX-C", "qty": 1}],
         "shipTo": {"x": 500, "y": 500}}))
    ex = json.loads(text)
    report.check("worked example ships everything from W2 in one shipment", ex.get("nodes") == ["EX-W2"],
                 f"nodes={ex.get('nodes')}, greedy={ex.get('explanation', {}).get('greedyBaseline', {}).get('nodes')}")
    return 0 if report.summary() else 1


if __name__ == "__main__":
    raise SystemExit(main())
