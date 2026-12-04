package com.aptos.inventory.allocation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Chooses fulfilment nodes: fewest shipments first, then shortest total distance
 * (sum of node-to-customer distances, one per shipment). A line may be split across nodes.
 *
 * <p>Key fact: for a fixed set of nodes, feasibility is just "for every SKU, the nodes together
 * have enough". So the problem is a search over node <em>sets</em>:
 * <ol>
 *   <li>Start from the greedy baseline (nearest node per line) as the incumbent, so the result
 *       is never worse than greedy, even if the search is cut short.</li>
 *   <li>Try set sizes k = lower bound, lower bound + 1, ... The first size with any feasible set
 *       is the minimum number of shipments.</li>
 *   <li>For each k, depth-first branch-and-bound over nodes sorted by distance, pruning a branch
 *       when (a) the cheapest possible completion is already longer than the best plan of this
 *       size, or (b) the remaining nodes cannot cover some SKU.</li>
 *   <li>Dominance pruning: node b is dominated by a if a has at least as much of every SKU and is
 *       not farther. If b has k or more dominators, some dominator is outside any k-set using b,
 *       so swapping b for it never makes the plan worse. Such b is skipped at size k.</li>
 *   <li>Cost bound: at most {@code budget} search nodes per plan. If it runs out, the best plan
 *       found so far is returned with optimal=false.</li>
 * </ol>
 * Pure function of its input: the same stock and order always give the same plan.
 */
public final class Allocator {

    private static final double EPS = 1e-9;
    private static final int NOT_CHOSEN_SHOWN = 8;

    private final long budget;

    public Allocator(long budget) {
        this.budget = budget;
    }

    public Plan plan(Map<String, Integer> demand, List<NodeStock> stock) {
        Problem p = new Problem(demand, stock);
        if (!p.shortSkus.isEmpty()) {
            return p.infeasible();
        }
        Choice greedy = p.nearestPerLine();
        Search search = new Search(p, budget, greedy);
        search.run();
        return p.toPlan(search.best, greedy, search);
    }

    /** The baseline the harness compares against: nearest node per line, splitting only when a node runs out. */
    public Plan greedy(Map<String, Integer> demand, List<NodeStock> stock) {
        Problem p = new Problem(demand, stock);
        if (!p.shortSkus.isEmpty()) {
            return p.infeasible();
        }
        Choice greedy = p.nearestPerLine();
        return p.toPlan(greedy, greedy, null);
    }

    // ------------------------------------------------------------------------------------------

    private record Cand(String id, double dist, int[] cap) {
    }

    /** A set of candidate indices (ascending, i.e. nearest first). */
    private record Choice(int[] idx, double dist, List<String> sortedIds) {
        int count() {
            return idx.length;
        }

        boolean betterThan(Choice o) {
            if (count() != o.count()) {
                return count() < o.count();
            }
            if (dist < o.dist - EPS) {
                return true;
            }
            if (dist > o.dist + EPS) {
                return false;
            }
            return compare(sortedIds, o.sortedIds) < 0; // deterministic tie-break
        }

        private static int compare(List<String> a, List<String> b) {
            for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
                int c = a.get(i).compareTo(b.get(i));
                if (c != 0) {
                    return c;
                }
            }
            return Integer.compare(a.size(), b.size());
        }
    }

    private static final class Problem {
        final String[] skus;
        final int[] qty;
        final int m;
        final Cand[] nodes;           // only nodes that can supply something; sorted by (distance, id)
        final int n;
        final int[] dominators;       // how many candidates dominate each candidate
        final int[] firstDominator;   // nearest dominator, or -1
        final List<String> shortSkus = new ArrayList<>();
        final List<Map<String, Object>> shortDetail = new ArrayList<>();

        Problem(Map<String, Integer> demand, List<NodeStock> stock) {
            TreeMap<String, Integer> sorted = new TreeMap<>(demand);
            m = sorted.size();
            skus = sorted.keySet().toArray(new String[0]);
            qty = sorted.values().stream().mapToInt(Integer::intValue).toArray();

            List<Cand> cands = new ArrayList<>();
            for (NodeStock ns : stock) {
                int[] cap = new int[m];
                boolean useful = false;
                for (int j = 0; j < m; j++) {
                    int usable = Math.max(0, ns.usable().getOrDefault(skus[j], 0));
                    cap[j] = Math.min(usable, qty[j]); // more than the order needs never helps
                    useful |= cap[j] > 0;
                }
                if (useful) {
                    cands.add(new Cand(ns.nodeId(), ns.distanceKm(), cap));
                }
            }
            cands.sort(Comparator.comparingDouble(Cand::dist).thenComparing(Cand::id));
            nodes = cands.toArray(new Cand[0]);
            n = nodes.length;

            for (int j = 0; j < m; j++) {
                long total = 0;
                for (Cand c : nodes) {
                    total += c.cap[j];
                }
                if (total < qty[j]) {
                    shortSkus.add(skus[j]);
                    shortDetail.add(map("sku", skus[j], "requested", qty[j], "sellableOnline", total));
                }
            }

            dominators = new int[n];
            firstDominator = new int[n];
            Arrays.fill(firstDominator, -1);
            for (int b = 0; b < n; b++) {
                for (int a = 0; a < n; a++) {
                    if (a != b && dominates(nodes[a], nodes[b])) {
                        dominators[b]++;
                        if (firstDominator[b] < 0) {
                            firstDominator[b] = a;
                        }
                    }
                }
            }
        }

        /** a can replace b in any plan without making it worse. Ties broken by id so the relation is strict. */
        private boolean dominates(Cand a, Cand b) {
            if (a.dist > b.dist) {
                return false;
            }
            boolean strictlyBetter = a.dist < b.dist;
            for (int j = 0; j < m; j++) {
                if (a.cap[j] < b.cap[j]) {
                    return false;
                }
                strictlyBetter |= a.cap[j] > b.cap[j];
            }
            return strictlyBetter || a.id.compareTo(b.id) < 0;
        }

        /** Max over SKUs of the fewest nodes that could cover that SKU alone. */
        int lowerBound() {
            int k = 1;
            for (int j = 0; j < m; j++) {
                int[] caps = new int[n];
                for (int i = 0; i < n; i++) {
                    caps[i] = nodes[i].cap[j];
                }
                Arrays.sort(caps);
                int need = qty[j];
                int used = 0;
                for (int i = n - 1; i >= 0 && need > 0; i--) {
                    need -= caps[i];
                    used++;
                }
                k = Math.max(k, used);
            }
            return k;
        }

        Choice nearestPerLine() {
            boolean[] used = new boolean[n];
            for (int j = 0; j < m; j++) {
                int need = qty[j];
                for (int i = 0; i < n && need > 0; i++) {
                    int take = Math.min(nodes[i].cap[j], need);
                    if (take > 0) {
                        used[i] = true;
                        need -= take;
                    }
                }
            }
            List<Integer> idx = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (used[i]) {
                    idx.add(i);
                }
            }
            return choice(idx.stream().mapToInt(Integer::intValue).toArray());
        }

        Choice choice(int[] idx) {
            double dist = 0;
            List<String> ids = new ArrayList<>(idx.length);
            for (int i : idx) {
                dist += nodes[i].dist;
                ids.add(nodes[i].id);
            }
            ids.sort(null);
            return new Choice(idx, dist, ids);
        }

        Plan infeasible() {
            Map<String, Object> explanation = map("result", "OUT_OF_STOCK", "short", shortDetail);
            return new Plan(false, List.copyOf(shortSkus), List.of(), List.of(), 0, 0, false, explanation);
        }

        Plan toPlan(Choice best, Choice greedy, Search search) {
            // Within the chosen nodes, take each SKU from the nearest node first.
            List<Assignment> assignments = new ArrayList<>();
            List<Map<String, Object>> chosen = new ArrayList<>();
            boolean optimal = search != null && !search.budgetHit;
            for (int i : best.idx) {
                List<Map<String, Object>> lines = new ArrayList<>();
                for (int j = 0; j < m; j++) {
                    int alreadyTaken = 0;
                    for (Assignment a : assignments) {
                        if (a.sku().equals(skus[j])) {
                            alreadyTaken += a.qty();
                        }
                    }
                    int take = Math.min(nodes[i].cap[j], qty[j] - alreadyTaken);
                    if (take > 0) {
                        assignments.add(new Assignment(nodes[i].id, skus[j], take));
                        lines.add(map("sku", skus[j], "qty", take));
                    }
                }
                chosen.add(map("nodeId", nodes[i].id, "distanceKm", round(nodes[i].dist), "lines", lines,
                        "why", whyChosen(lines, best, greedy, search)));
            }
            assignments.sort(Comparator.comparing(Assignment::nodeId).thenComparing(Assignment::sku));

            List<String> nodeIds = new ArrayList<>();
            for (int i : best.idx) {
                nodeIds.add(nodes[i].id);
            }

            Map<String, Object> explanation = new LinkedHashMap<>();
            explanation.put("objective", "fewest shipments, then shortest total distance");
            explanation.put("result", map("shipments", best.count(), "distanceKm", round(best.dist), "optimal", optimal));
            explanation.put("chosen", chosen);
            explanation.put("notChosen", notChosen(best, search));
            List<String> greedyIds = new ArrayList<>();
            for (int i : greedy.idx) {
                greedyIds.add(nodes[i].id);
            }
            explanation.put("greedyBaseline", map("rule", "nearest node per line", "shipments", greedy.count(),
                    "distanceKm", round(greedy.dist), "nodes", greedyIds));
            if (search != null) {
                explanation.put("search", map("candidates", n, "lowerBoundShipments", search.lowerBound,
                        "nodesVisited", search.visited, "budget", search.budget, "budgetExhausted", search.budgetHit));
            }
            return new Plan(true, List.of(), List.copyOf(assignments), List.copyOf(nodeIds), best.count(),
                    best.dist, optimal, explanation);
        }

        private String whyChosen(List<Map<String, Object>> lines, Choice best, Choice greedy, Search search) {
            StringBuilder why = new StringBuilder("ships ");
            for (int t = 0; t < lines.size(); t++) {
                why.append(t == 0 ? "" : ", ").append(lines.get(t).get("qty")).append("x").append(lines.get(t).get("sku"));
            }
            if (search == null) {
                why.append("; nearest node holding these lines");
            } else if (search.budgetHit) {
                why.append("; part of the best plan found within the search budget");
            } else if (best.count() == 1) {
                why.append("; nearest node that can ship the whole order in one shipment");
            } else {
                why.append("; part of the shortest plan with the minimum ").append(best.count()).append(" shipments");
            }
            if (greedy.count() > best.count()) {
                why.append(" (nearest-node-per-line would need ").append(greedy.count()).append(" shipments)");
            }
            return why.toString();
        }

        private List<Map<String, Object>> notChosen(Choice best, Search search) {
            List<Map<String, Object>> out = new ArrayList<>();
            boolean[] inBest = new boolean[n];
            for (int i : best.idx) {
                inBest[i] = true;
            }
            int k = best.count();
            for (int i = 0; i < n && out.size() < NOT_CHOSEN_SHOWN; i++) {
                if (inBest[i]) {
                    continue;
                }
                List<String> missing = new ArrayList<>();
                for (int j = 0; j < m; j++) {
                    if (nodes[i].cap[j] < qty[j]) {
                        missing.add(skus[j]);
                    }
                }
                String why;
                if (search == null) {
                    why = "not the nearest node for any line";
                } else if (search.budgetHit) {
                    why = "not selected within the search budget";
                } else if (missing.isEmpty()) {
                    why = "could ship the whole order alone, but is farther ("
                            + round(nodes[i].dist) + " km vs " + round(best.dist) + " km)";
                } else if (dominators[i] >= k && firstDominator[i] >= 0) {
                    why = "dominated by " + nodes[firstDominator[i]].id
                            + " (at least as much of every line and not farther)";
                } else if (k == 1) {
                    why = "cannot ship the whole order alone (short of " + String.join(", ", missing) + ")";
                } else {
                    why = "no " + k + "-shipment plan using it is shorter than the chosen one";
                }
                out.add(map("nodeId", nodes[i].id, "distanceKm", round(nodes[i].dist), "why", why));
            }
            return out;
        }
    }

    /** Iterative deepening on the number of shipments, branch-and-bound on distance. */
    private static final class Search {
        final Problem p;
        final long budget;
        Choice best;
        long visited;
        boolean budgetHit;
        int lowerBound;

        // state for the current set size k
        private int k;
        private int[] order;     // candidate indices kept at this k, nearest first
        private double[] prefix; // prefix[t] = sum of distances of order[0..t-1]
        private int[][] suffix;  // suffix[t][j] = total supply of sku j in order[t..]
        private int[] remaining;
        private int[] stack;
        private int depth;

        Search(Problem p, long budget, Choice incumbent) {
            this.p = p;
            this.budget = budget;
            this.best = incumbent;
        }

        void run() {
            lowerBound = p.lowerBound();
            for (k = lowerBound; k <= best.count(); k++) {
                prepare();
                dfs(0, 0.0);
                if (budgetHit || best.count() <= k) {
                    return;
                }
            }
        }

        private void prepare() {
            List<Integer> keep = new ArrayList<>();
            for (int i = 0; i < p.n; i++) {
                if (p.dominators[i] < k) {
                    keep.add(i);
                }
            }
            order = keep.stream().mapToInt(Integer::intValue).toArray();
            int nf = order.length;
            prefix = new double[nf + 1];
            suffix = new int[nf + 1][p.m];
            for (int t = 0; t < nf; t++) {
                prefix[t + 1] = prefix[t] + p.nodes[order[t]].dist;
            }
            for (int t = nf - 1; t >= 0; t--) {
                for (int j = 0; j < p.m; j++) {
                    suffix[t][j] = suffix[t + 1][j] + p.nodes[order[t]].cap[j];
                }
            }
            remaining = p.qty.clone();
            stack = new int[k];
            depth = 0;
        }

        private double bound() {
            return best.count() == k ? best.dist : Double.POSITIVE_INFINITY;
        }

        private void dfs(int start, double dist) {
            if (++visited > budget) {
                budgetHit = true;
                return;
            }
            if (covered()) {
                Choice candidate = p.choice(Arrays.copyOf(stack, depth));
                if (candidate.betterThan(best)) {
                    best = candidate;
                }
                return;
            }
            int r = k - depth;
            if (r == 0) {
                return;
            }
            for (int j = 0; j < p.m; j++) {
                if (remaining[j] > suffix[start][j]) {
                    return; // even every remaining node together cannot cover sku j
                }
            }
            for (int t = start; t + r <= order.length; t++) {
                if (dist + prefix[t + r] - prefix[t] > bound() + EPS) {
                    break; // cheapest completion from here is already too long; later t are only longer
                }
                Cand c = p.nodes[order[t]];
                int[] taken = take(c);
                if (taken == null) {
                    continue; // supplies nothing still needed
                }
                stack[depth++] = order[t];
                dfs(t + 1, dist + c.dist);
                depth--;
                for (int j = 0; j < p.m; j++) {
                    remaining[j] += taken[j];
                }
                if (budgetHit) {
                    return;
                }
            }
        }

        private boolean covered() {
            for (int need : remaining) {
                if (need > 0) {
                    return false;
                }
            }
            return true;
        }

        private int[] take(Cand c) {
            int[] taken = null;
            for (int j = 0; j < p.m; j++) {
                int t = Math.min(c.cap[j], remaining[j]);
                if (t > 0) {
                    if (taken == null) {
                        taken = new int[p.m];
                    }
                    taken[j] = t;
                    remaining[j] -= t;
                }
            }
            return taken;
        }
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    private static double round(double km) {
        return Math.round(km * 10) / 10.0;
    }
}
