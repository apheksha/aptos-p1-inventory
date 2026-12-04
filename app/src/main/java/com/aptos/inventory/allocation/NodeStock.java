package com.aptos.inventory.allocation;

import java.util.Map;

/**
 * What one fulfilment node can give an online order right now.
 *
 * @param usable sku -> units sellable online (on_hand - reserved - sold - safety_stock, never negative)
 */
public record NodeStock(String nodeId, double distanceKm, Map<String, Integer> usable) {
}
