package com.aptos.inventory.allocation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Checks the branch-and-bound against brute force (every subset of nodes) on thousands of random
 * small instances. Any pruning mistake (bounds, dominance) shows up here as a wrong optimum.
 */
class AllocatorPropertyTest {

    @Test
    void matchesBruteForceOnRandomInstances() {
        Allocator allocator = new Allocator(1_000_000);
        Random rnd = new Random(42);
        int feasibleCases = 0;
        int greedyWorse = 0;
        for (int round = 0; round < 3000; round++) {
            int nodes = 1 + rnd.nextInt(9);
            int skus = 1 + rnd.nextInt(4);
            Map<String, Integer> demand = new TreeMap<>();
            for (int s = 0; s < skus; s++) {
                demand.put("K" + s, 1 + rnd.nextInt(3));
            }
            List<NodeStock> stock = new ArrayList<>();
            for (int i = 0; i < nodes; i++) {
                Map<String, Integer> usable = new HashMap<>();
                for (int s = 0; s < skus; s++) {
                    if (rnd.nextDouble() < 0.6) {
                        usable.put("K" + s, rnd.nextInt(4));
                    }
                }
                // integer distances make exact ties (and so the tie-break) common
                stock.add(new NodeStock("N" + i, rnd.nextInt(20), usable));
            }

            Plan plan = allocator.plan(demand, stock);
            double[] best = bruteForce(demand, stock);
            if (best == null) {
                assertTrue(!plan.feasible(), "round " + round + ": brute force says infeasible");
                continue;
            }
            feasibleCases++;
            assertTrue(plan.feasible(), "round " + round);
            assertTrue(plan.optimal(), "round " + round);
            assertEquals((int) best[0], plan.shipments(), "round " + round + " shipments");
            assertEquals(best[1], plan.distanceKm(), 1e-6, "round " + round + " distance");
            assertValid(demand, stock, plan, round);

            Plan greedy = allocator.greedy(demand, stock);
            assertTrue(plan.shipments() <= greedy.shipments(), "round " + round + " worse than greedy");
            if (plan.shipments() < greedy.shipments()) {
                greedyWorse++;
            }
        }
        assertTrue(feasibleCases > 1000, "too few feasible cases: " + feasibleCases);
        assertTrue(greedyWorse > 0, "the generator never produced a case where greedy splits needlessly");
    }

    /** Every unit is assigned, no node gives more than it has, and the node count is the shipment count. */
    private static void assertValid(Map<String, Integer> demand, List<NodeStock> stock, Plan plan, int round) {
        Map<String, Integer> given = new HashMap<>();
        for (Assignment a : plan.assignments()) {
            NodeStock node = stock.stream().filter(n -> n.nodeId().equals(a.nodeId())).findFirst().orElseThrow();
            assertTrue(a.qty() <= node.usable().getOrDefault(a.sku(), 0), "round " + round + " overdraws " + a);
            given.merge(a.sku(), a.qty(), Integer::sum);
        }
        assertEquals(demand, new TreeMap<>(given), "round " + round + " assigned units");
        long distinctNodes = plan.assignments().stream().map(Assignment::nodeId).distinct().count();
        assertEquals((long) plan.shipments(), distinctNodes, "round " + round);
    }

    /** {shipments, distance} of the best subset, or null if none covers the demand. */
    private static double[] bruteForce(Map<String, Integer> demand, List<NodeStock> stock) {
        double[] best = null;
        int n = stock.size();
        for (int mask = 1; mask < (1 << n); mask++) {
            int count = Integer.bitCount(mask);
            double dist = 0;
            Map<String, Integer> supply = new HashMap<>();
            for (int i = 0; i < n; i++) {
                if ((mask & (1 << i)) != 0) {
                    dist += stock.get(i).distanceKm();
                    stock.get(i).usable().forEach((k, v) -> supply.merge(k, Math.max(v, 0), Integer::sum));
                }
            }
            boolean covers = demand.entrySet().stream().allMatch(e -> supply.getOrDefault(e.getKey(), 0) >= e.getValue());
            // only count subsets where every node is needed would be stricter; the optimum is the same
            if (covers && (best == null || count < best[0] || (count == best[0] && dist < best[1] - 1e-9))) {
                best = new double[]{count, dist};
            }
        }
        return best;
    }
}
