package com.aptos.inventory.allocation;

import java.util.List;
import java.util.Map;

/**
 * Result of allocation.
 *
 * @param shortSkus   SKUs without enough online-sellable stock (only when not feasible)
 * @param assignments units per node and sku, sorted by node then sku
 * @param nodes       nodes used, nearest first; nodes.size() == shipments
 * @param optimal     false only if the search budget ran out (the plan is then still no worse than greedy)
 * @param explanation "why this node" data, stored with the reservation
 */
public record Plan(boolean feasible,
                   List<String> shortSkus,
                   List<Assignment> assignments,
                   List<String> nodes,
                   int shipments,
                   double distanceKm,
                   boolean optimal,
                   Map<String, Object> explanation) {
}
