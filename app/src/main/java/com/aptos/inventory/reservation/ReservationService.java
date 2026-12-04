package com.aptos.inventory.reservation;

import com.aptos.inventory.allocation.Allocator;
import com.aptos.inventory.allocation.Assignment;
import com.aptos.inventory.allocation.NodeStock;
import com.aptos.inventory.allocation.Plan;
import com.aptos.inventory.allocation.Point;
import com.aptos.inventory.db.Db;
import com.aptos.inventory.idempotency.IdempotencyStore;
import com.aptos.inventory.web.ApiResponse;
import com.aptos.inventory.web.Json;
import com.aptos.inventory.web.Requests;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** POST /reservations, plus the hold logic that one-step checkout reuses. */
public final class ReservationService {

    private static final String ENDPOINT = "POST /reservations";

    /** Outcome of trying to hold stock: either a reservation id or the plan that says what is short. */
    public record Hold(UUID id, long expiresAtMillis, Plan plan) {
        public boolean ok() {
            return id != null;
        }
    }

    private final IdempotencyStore idempotency;
    private final Allocator allocator;
    private final HotSkuQueue queue;
    private final int ttlSeconds;

    public ReservationService(IdempotencyStore idempotency, Allocator allocator, HotSkuQueue queue, int ttlSeconds) {
        this.idempotency = idempotency;
        this.allocator = allocator;
        this.queue = queue;
        this.ttlSeconds = ttlSeconds;
    }

    public ApiResponse reserve(String key, String body) {
        try {
            Requests.requireIdempotencyKey(key);
            Requests.Reserve request = Requests.reserve(body);
            String hash = IdempotencyStore.hash(ENDPOINT, body);
            // Claim, hold and store the response in ONE transaction: a crash anywhere rolls all of it back.
            ApiResponse response = queue.execute(new HotSkuQueue.Job<ApiResponse>(request.demand().keySet(),
                    c -> idempotency.claim(c, key, hash),
                    c -> {
                        Hold hold = hold(c, request.demand(), request.shipTo(), "HELD");
                        ApiResponse r = hold.ok() ? ApiResponse.of(201, heldBody(hold)) : outOfStock(hold.plan());
                        idempotency.complete(c, key, r);
                        return r;
                    },
                    null));
            return response != null ? response : idempotency.await(key, hash);
        } catch (ApiResponse.Rejected e) {
            return e.response();
        }
    }

    /**
     * Locks the stock rows of the requested SKUs, plans the allocation on those locked numbers and
     * holds the units on the chosen nodes. Runs inside the caller's transaction.
     */
    public Hold hold(Connection c, Map<String, Integer> demand, Point shipTo, String status) throws SQLException {
        List<NodeStock> candidates = StockLedger.candidates(c, demand.keySet(), shipTo, true);
        Plan plan = allocator.plan(demand, candidates);
        if (!plan.feasible()) {
            return new Hold(null, 0, plan);
        }
        StockLedger.hold(c, plan.assignments());
        UUID id = UUID.randomUUID();
        long expiresAt = Db.one(c, "INSERT INTO reservations (id, status, ship_x_km, ship_y_km, expires_at, plan) "
                        + "VALUES (?, ?, ?, ?, now() + make_interval(secs => ?), ?) "
                        + "RETURNING (extract(epoch FROM expires_at) * 1000)::bigint AS expires_ms",
                rs -> rs.getLong("expires_ms"),
                id, status, shipTo.x(), shipTo.y(), (double) ttlSeconds, Json.write(plan.explanation())).orElseThrow();
        for (Assignment a : plan.assignments()) {
            Db.update(c, "INSERT INTO reservation_lines (reservation_id, sku, node_id, qty) VALUES (?, ?, ?, ?)",
                    id, a.sku(), a.nodeId(), a.qty());
        }
        return new Hold(id, expiresAt, plan);
    }

    public static ApiResponse outOfStock(Plan plan) {
        return ApiResponse.of(409, Json.obj("error", "OUT_OF_STOCK",
                "message", "Not enough stock available for online sale", "skus", plan.shortSkus()));
    }

    private static Map<String, Object> heldBody(Hold hold) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Assignment a : hold.plan().assignments()) {
            lines.add(Json.obj("sku", a.sku(), "nodeId", a.nodeId(), "qty", a.qty()));
        }
        return Json.obj("reservationId", hold.id().toString(), "status", "HELD",
                "expiresAt", Instant.ofEpochMilli(hold.expiresAtMillis()).toString(),
                "shipments", hold.plan().shipments(),
                "distanceKm", Math.round(hold.plan().distanceKm() * 10) / 10.0,
                "lines", lines);
    }
}
