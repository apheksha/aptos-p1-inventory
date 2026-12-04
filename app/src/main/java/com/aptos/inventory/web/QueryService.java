package com.aptos.inventory.web;

import com.aptos.inventory.allocation.Allocator;
import com.aptos.inventory.allocation.Assignment;
import com.aptos.inventory.allocation.NodeStock;
import com.aptos.inventory.allocation.Plan;
import com.aptos.inventory.db.Db;
import com.aptos.inventory.reservation.StockLedger;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-only endpoints: orders, reservations, stock, and the allocation dry run / explanation. */
public final class QueryService {

    private final Db db;
    private final Allocator allocator;

    public QueryService(Db db, Allocator allocator) {
        this.db = db;
        this.allocator = allocator;
    }

    public ApiResponse order(String rawId) {
        try {
            UUID id = Requests.uuid(rawId, "orderId");
            return db.tx(c -> {
                record Row(String status, long amount, String reservationId, int attempts) {
                }
                var row = Db.one(c, "SELECT status, amount_minor, reservation_id, attempts FROM orders WHERE id = ?",
                        rs -> new Row(rs.getString("status"), rs.getLong("amount_minor"),
                                rs.getString("reservation_id"), rs.getInt("attempts")), id);
                if (row.isEmpty()) {
                    return ApiResponse.error(404, "ORDER_NOT_FOUND", "No order " + id);
                }
                List<Map<String, Object>> history = Db.query(c, "SELECT status, replica, detail, "
                                + "(extract(epoch FROM at) * 1000)::bigint AS at_ms FROM order_events WHERE order_id = ? ORDER BY id",
                        rs -> Json.obj("status", rs.getString("status"), "replica", rs.getString("replica"),
                                "detail", rs.getString("detail"), "at", Instant.ofEpochMilli(rs.getLong("at_ms")).toString()), id);
                return ApiResponse.of(200, Json.obj("orderId", id.toString(), "status", row.get().status(),
                        "amountMinor", row.get().amount(), "reservationId", row.get().reservationId(),
                        "paymentAttempts", row.get().attempts(), "shipments", shipments(c, id), "history", history));
            });
        } catch (ApiResponse.Rejected e) {
            return e.response();
        }
    }

    /** Level 3 "why this node": the explanation recorded when the order's units were allocated. */
    public ApiResponse orderAllocation(String rawId) {
        try {
            UUID id = Requests.uuid(rawId, "orderId");
            return db.tx(c -> Db.one(c, "SELECT r.plan FROM orders o JOIN reservations r ON r.id = o.reservation_id WHERE o.id = ?",
                            rs -> ApiResponse.of(200, Json.obj("orderId", id.toString(), "allocation", tree(rs.getString("plan")))), id)
                    .orElse(ApiResponse.error(404, "ORDER_NOT_FOUND", "No order " + id)));
        } catch (ApiResponse.Rejected e) {
            return e.response();
        }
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

    /** POST /allocations/plan: dry run against current stock, holds nothing. */
    public ApiResponse preview(String body) {
        try {
            Requests.Preview p = Requests.preview(body);
            List<NodeStock> candidates = db.tx(c -> StockLedger.candidates(c, p.demand().keySet(), p.shipTo(), false));
            Plan plan = p.greedy() ? allocator.greedy(p.demand(), candidates) : allocator.plan(p.demand(), candidates);
            List<Map<String, Object>> lines = new ArrayList<>();
            for (Assignment a : plan.assignments()) {
                lines.add(Json.obj("sku", a.sku(), "nodeId", a.nodeId(), "qty", a.qty()));
            }
            return ApiResponse.of(200, Json.obj("strategy", p.greedy() ? "greedy" : "optimal",
                    "feasible", plan.feasible(), "shipments", plan.shipments(),
                    "distanceKm", Math.round(plan.distanceKm() * 10) / 10.0, "nodes", plan.nodes(),
                    "lines", lines, "explanation", plan.explanation()));
        } catch (ApiResponse.Rejected e) {
            return e.response();
        }
    }

    private static List<Map<String, Object>> shipments(Connection c, UUID orderId) throws SQLException {
        record Line(String nodeId, String sku, int qty) {
        }
        List<Line> lines = Db.query(c, "SELECT node_id, sku, qty FROM shipment_lines WHERE order_id = ? ORDER BY node_id, sku",
                rs -> new Line(rs.getString("node_id"), rs.getString("sku"), rs.getInt("qty")), orderId);
        Map<String, List<Map<String, Object>>> byNode = new LinkedHashMap<>();
        for (Line l : lines) {
            byNode.computeIfAbsent(l.nodeId(), n -> new ArrayList<>()).add(Json.obj("sku", l.sku(), "qty", l.qty()));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        byNode.forEach((node, nodeLines) -> out.add(Json.obj("nodeId", node, "lines", nodeLines)));
        return out;
    }

    private static JsonNode tree(String json) {
        try {
            return Json.MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored plan is not JSON", e);
        }
    }
}
