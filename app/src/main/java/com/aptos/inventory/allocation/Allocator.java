package com.aptos.inventory.allocation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * First version: nearest node per line, splitting a line only when that node runs out.
 * Correct (never over-assigns), but it splits orders that one farther node could ship whole.
 * TODO: replace with a search over node sets (fewest shipments first, then distance).
 */
public final class Allocator {

    public Plan plan(Map<String, Integer> demand, List<NodeStock> stock) {
        List<NodeStock> byDistance = new ArrayList<>(stock);
        byDistance.sort(Comparator.comparingDouble(NodeStock::distanceKm).thenComparing(NodeStock::nodeId));

        List<Assignment> assignments = new ArrayList<>();
        List<String> shortSkus = new ArrayList<>();
        List<Map<String, Object>> shortDetail = new ArrayList<>();
        for (Map.Entry<String, Integer> line : new TreeMap<>(demand).entrySet()) {
            int need = line.getValue();
            for (NodeStock node : byDistance) {
                int take = Math.min(Math.max(0, node.usable().getOrDefault(line.getKey(), 0)), need);
                if (take > 0) {
                    assignments.add(new Assignment(node.nodeId(), line.getKey(), take));
                    need -= take;
                }
                if (need == 0) {
                    break;
                }
            }
            if (need > 0) {
                shortSkus.add(line.getKey());
                shortDetail.add(map("sku", line.getKey(), "requested", line.getValue(),
                        "sellableOnline", line.getValue() - need));
            }
        }
        if (!shortSkus.isEmpty()) {
            return new Plan(false, shortSkus, List.of(), List.of(), 0, 0, false,
                    map("result", "OUT_OF_STOCK", "short", shortDetail));
        }

        Map<String, Double> distance = new HashMap<>();
        stock.forEach(n -> distance.put(n.nodeId(), n.distanceKm()));
        Set<String> nodes = new LinkedHashSet<>();
        for (NodeStock n : byDistance) {
            if (assignments.stream().anyMatch(a -> a.nodeId().equals(n.nodeId()))) {
                nodes.add(n.nodeId());
            }
        }
        double km = nodes.stream().mapToDouble(distance::get).sum();
        assignments.sort(Comparator.comparing(Assignment::nodeId).thenComparing(Assignment::sku));
        return new Plan(true, List.of(), List.copyOf(assignments), List.copyOf(nodes), nodes.size(), km, false,
                map("rule", "nearest node per line", "shipments", nodes.size(), "distanceKm", Math.round(km * 10) / 10.0));
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }
}
