package com.aptos.inventory.web;

import com.aptos.inventory.allocation.Point;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Parses and validates request bodies. Anything invalid becomes a 400 before any state changes. */
public final class Requests {

    public record Reserve(Map<String, Integer> demand, Point shipTo) {
    }

    /** Either reservationId is set (two-step flow) or demand + shipTo are (one-step checkout). */
    public record Checkout(UUID reservationId, Map<String, Integer> demand, Point shipTo, String paymentToken) {
    }

    public record Preview(Map<String, Integer> demand, Point shipTo, boolean greedy) {
    }

    public record LineJson(String sku, Integer qty) {
    }

    public record PointJson(Double x, Double y) {
    }

    public record BodyJson(String reservationId, List<LineJson> lines, PointJson shipTo,
                           String paymentToken, String strategy) {
    }

    private static final int MAX_LINES = 50;
    private static final int MAX_QTY = 1000;

    private Requests() {
    }

    public static void requireIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            throw new ApiResponse.Rejected(400, "MISSING_IDEMPOTENCY_KEY", "Every write needs an Idempotency-Key header");
        }
        if (key.length() > 200) {
            throw new ApiResponse.Rejected(400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key is longer than 200 characters");
        }
    }

    public static Reserve reserve(String body) {
        BodyJson json = parse(body);
        return new Reserve(demand(json.lines()), point(json.shipTo()));
    }

    public static Checkout checkout(String body) {
        BodyJson json = parse(body);
        if (json.paymentToken() == null || json.paymentToken().isBlank()) {
            throw bad("paymentToken is required");
        }
        if (json.reservationId() != null) {
            if (json.lines() != null) {
                throw bad("send either reservationId or lines, not both");
            }
            return new Checkout(uuid(json.reservationId(), "reservationId"), null, null, json.paymentToken());
        }
        return new Checkout(null, demand(json.lines()), point(json.shipTo()), json.paymentToken());
    }

    public static Preview preview(String body) {
        BodyJson json = parse(body);
        String strategy = json.strategy() == null ? "optimal" : json.strategy();
        if (!strategy.equals("optimal") && !strategy.equals("greedy")) {
            throw bad("strategy must be optimal or greedy");
        }
        return new Preview(demand(json.lines()), point(json.shipTo()), strategy.equals("greedy"));
    }

    public static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw bad(field + " is not a UUID");
        }
    }

    private static BodyJson parse(String body) {
        if (body == null || body.isBlank()) {
            throw bad("request body is required");
        }
        try {
            return Json.MAPPER.readValue(body, BodyJson.class);
        } catch (JsonProcessingException e) {
            throw bad("request body is not valid JSON for this endpoint");
        }
    }

    /** Merges lines into sku -> qty (sorted by sku, so everything downstream is deterministic). */
    private static Map<String, Integer> demand(List<LineJson> lines) {
        if (lines == null || lines.isEmpty()) {
            throw bad("lines must not be empty");
        }
        if (lines.size() > MAX_LINES) {
            throw bad("at most " + MAX_LINES + " lines per request");
        }
        Map<String, Integer> demand = new TreeMap<>();
        for (LineJson line : lines) {
            if (line == null || line.sku() == null || line.sku().isBlank() || line.sku().length() > 64) {
                throw bad("every line needs a sku of 1-64 characters");
            }
            if (line.qty() == null || line.qty() < 1 || line.qty() > MAX_QTY) {
                throw bad("qty must be between 1 and " + MAX_QTY);
            }
            demand.merge(line.sku(), line.qty(), Integer::sum);
            if (demand.get(line.sku()) > MAX_QTY) {
                throw bad("total qty per sku must be at most " + MAX_QTY);
            }
        }
        return demand;
    }

    private static Point point(PointJson p) {
        if (p == null || p.x() == null || p.y() == null || p.x().isNaN() || p.y().isNaN()
                || p.x().isInfinite() || p.y().isInfinite()) {
            throw bad("shipTo {x, y} in km is required");
        }
        return new Point(p.x(), p.y());
    }

    private static ApiResponse.Rejected bad(String message) {
        return new ApiResponse.Rejected(400, "INVALID_REQUEST", message);
    }
}
