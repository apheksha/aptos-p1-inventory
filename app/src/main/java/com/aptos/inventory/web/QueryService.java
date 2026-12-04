package com.aptos.inventory.web;

import com.aptos.inventory.db.Db;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-only endpoints: reservations and stock. */
public final class QueryService {

    private final Db db;

    public QueryService(Db db) {
        this.db = db;
    }

    public ApiResponse reservation(String rawId) {
        try {
            UUID id = Requests.uuid(rawId, "reservationId");
            return db.tx(c -> {
                record Row(String status, long expiresMs, String plan) {
                }
                var row = Db.one(c, "SELECT status, (extract(epoch FROM expires_at) * 1000)::bigint AS expires_ms, plan "
                        + "FROM reservations WHERE id = ?", rs -> new Row(rs.getString("status"), rs.getLong("expires_ms"),
                        rs.getString("plan")), id);
                if (row.isEmpty()) {
                    return ApiResponse.error(404, "RESERVATION_NOT_FOUND", "No reservation " + id);
                }
                List<Map<String, Object>> lines = Db.query(c, "SELECT sku, node_id, qty FROM reservation_lines "
                                + "WHERE reservation_id = ? ORDER BY node_id, sku",
                        rs -> Json.obj("sku", rs.getString("sku"), "nodeId", rs.getString("node_id"), "qty", rs.getInt("qty")), id);
                return ApiResponse.of(200, Json.obj("reservationId", id.toString(), "status", row.get().status(),
                        "expiresAt", Instant.ofEpochMilli(row.get().expiresMs()).toString(), "lines", lines,
                        "allocation", tree(row.get().plan())));
            });
        } catch (ApiResponse.Rejected e) {
            return e.response();
        }
    }

    public ApiResponse stock(String sku) {
        return db.tx(c -> {
            List<Map<String, Object>> nodes = Db.query(c, "SELECT node_id, on_hand, safety_stock, reserved, sold "
                            + "FROM stock WHERE sku = ? ORDER BY node_id",
                    rs -> {
                        int onHand = rs.getInt("on_hand");
                        int safety = rs.getInt("safety_stock");
                        int reserved = rs.getInt("reserved");
                        int sold = rs.getInt("sold");
                        int available = onHand - reserved - sold;
                        return Json.obj("nodeId", rs.getString("node_id"), "onHand", onHand, "safetyStock", safety,
                                "reserved", reserved, "sold", sold, "available", available,
                                "sellableOnline", Math.max(available - safety, 0));
                    }, sku);
            if (nodes.isEmpty()) {
                return ApiResponse.error(404, "SKU_NOT_FOUND", "No stock rows for " + sku);
            }
            return ApiResponse.of(200, Json.obj("sku", sku, "nodes", nodes));
        });
    }

    private static JsonNode tree(String json) {
        try {
            return Json.MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored plan is not JSON", e);
        }
    }
}
