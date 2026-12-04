package com.aptos.inventory.allocation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class AllocatorTest {

    private final Allocator allocator = new Allocator(200_000);

    /** "A:2,B:1" -> {A=2, B=1} */
    static Map<String, Integer> units(String spec) {
        Map<String, Integer> m = new TreeMap<>();
        for (String part : spec.split(",")) {
            String[] kv = part.split(":");
            m.put(kv[0], Integer.parseInt(kv[1]));
        }
        return m;
    }

    static NodeStock node(String id, double km, String stock) {
        return new NodeStock(id, km, units(stock));
    }

    @Test
    void fewestShipmentsBeatsNearestNodePerLine() {
        // Worked example: W1 (10 km) has A and B, S7 (5 km) has C, W2 (40 km) has A, B and C.
        List<NodeStock> stock = List.of(node("W1", 10, "A:5,B:5"), node("S7", 5, "C:5"), node("W2", 40, "A:5,B:5,C:5"));
        Plan plan = allocator.plan(units("A:1,B:1,C:1"), stock);
        assertEquals(List.of("W2"), plan.nodes());
        assertEquals(1, plan.shipments());
        assertTrue(plan.optimal());

        Plan greedy = allocator.greedy(units("A:1,B:1,C:1"), stock);
        assertEquals(2, greedy.shipments(), "greedy should use W1 + S7");
        assertEquals(List.of("S7", "W1"), greedy.nodes());
    }

    @Test
    void safetyStockIsNotOffered() {
        // S7 has 3 of A with safety 2: only 1 usable (the ledger passes usable = on_hand - safety).
        List<NodeStock> stock = List.of(node("S7", 1, "A:1"), node("W1", 30, "A:10"));
        Plan plan = allocator.plan(units("A:2"), stock);
        assertEquals(List.of("W1"), plan.nodes(), "S7 cannot ship 2 without touching safety stock");
    }

    @Test
    void splitsALineWhenNoSingleNodeHasEnough() {
        List<NodeStock> stock = List.of(node("X", 5, "A:2"), node("Y", 7, "A:2"), node("Z", 9, "A:1"));
        Plan plan = allocator.plan(units("A:3"), stock);
        assertEquals(2, plan.shipments());
        assertEquals(List.of("X", "Y"), plan.nodes());
        int total = plan.assignments().stream().mapToInt(Assignment::qty).sum();
        assertEquals(3, total);
    }

    @Test
    void amongMinimumShipmentPlansPicksTheShortest() {
        // {N1,N4} = 2+40, {N2,N3} = 10+11. Both are 2 shipments; the second is shorter.
        List<NodeStock> stock = List.of(node("N1", 2, "A:1"), node("N2", 10, "A:1"), node("N3", 11, "B:1"),
                node("N4", 40, "B:1"), node("N5", 12, "A:1"));
        Plan plan = allocator.plan(units("A:1,B:1"), stock);
        assertEquals(List.of("N1", "N3"), plan.nodes());
        assertEquals(13.0, plan.distanceKm(), 1e-9);
    }

    @Test
    void reportsWhichSkusAreShort() {
        Plan plan = allocator.plan(units("A:3,B:1"), List.of(node("X", 1, "A:2,B:1")));
        assertFalse(plan.feasible());
        assertEquals(List.of("A"), plan.shortSkus());
    }

    @Test
    void tiesAreBrokenTheSameWayEveryTime() {
        List<NodeStock> stock = new ArrayList<>(List.of(node("N2", 10, "A:1"), node("N1", 10, "A:1"), node("N3", 10, "A:1")));
        Plan first = allocator.plan(units("A:1"), stock);
        assertEquals(List.of("N1"), first.nodes());
        for (int i = 0; i < 1000; i++) {
            java.util.Collections.rotate(stock, 1); // input order must not matter
            Plan again = allocator.plan(units("A:1"), stock);
            assertEquals(first.nodes(), again.nodes());
            assertEquals(first.assignments(), again.assignments());
            assertEquals(first.explanation(), again.explanation());
        }
    }

    @Test
    void outOfBudgetIsNeverWorseThanGreedy() {
        List<NodeStock> stock = List.of(node("W1", 10, "A:5,B:5"), node("S7", 5, "C:5"), node("W2", 40, "A:5,B:5,C:5"));
        Plan plan = new Allocator(1).plan(units("A:1,B:1,C:1"), stock);
        assertFalse(plan.optimal());
        assertTrue(plan.shipments() <= 2);
    }

    @Test
    void explanationSaysWhyEachNodeWasOrWasNotUsed() {
        List<NodeStock> stock = List.of(node("W1", 10, "A:5,B:5"), node("S7", 5, "C:5"), node("W2", 40, "A:5,B:5,C:5"));
        Map<String, Object> ex = allocator.plan(units("A:1,B:1,C:1"), stock).explanation();
        String text = ex.toString();
        assertTrue(text.contains("nodeId=W2"), text);
        assertTrue(text.contains("nearest node that can ship the whole order in one shipment"), text);
        assertTrue(text.contains("short of C"), "W1 should be explained as missing C: " + text);
        assertTrue(text.contains("short of A, B"), "S7 should be explained as missing A and B: " + text);
        assertTrue(text.contains("nearest-node-per-line would need 2 shipments"), text);
    }

    @Test
    void largeRealisticInstanceStaysWithinBudget() {
        // 205 nodes, 6-line order where no single node has everything.
        java.util.Random rnd = new java.util.Random(7);
        List<NodeStock> stock = new ArrayList<>();
        for (int i = 0; i < 205; i++) {
            Map<String, Integer> usable = new HashMap<>();
            for (int s = 0; s < 6; s++) {
                if (rnd.nextDouble() < 0.3) {
                    usable.put("S" + s, 1 + rnd.nextInt(2));
                }
            }
            stock.add(new NodeStock("N" + i, rnd.nextDouble() * 100, usable));
        }
        long start = System.nanoTime();
        Plan plan = allocator.plan(units("S0:1,S1:1,S2:1,S3:1,S4:1,S5:1"), stock);
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(plan.feasible());
        assertTrue(plan.shipments() <= allocator.greedy(units("S0:1,S1:1,S2:1,S3:1,S4:1,S5:1"), stock).shipments());
        assertTrue(ms < 2000, "took " + ms + " ms");
    }
}
