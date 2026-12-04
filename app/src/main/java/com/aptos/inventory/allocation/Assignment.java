package com.aptos.inventory.allocation;

/** qty units of sku ship from nodeId. */
public record Assignment(String nodeId, String sku, int qty) {
}
