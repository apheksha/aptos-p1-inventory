package com.aptos.inventory.checkout;

import com.aptos.inventory.db.Db;
import com.aptos.inventory.idempotency.IdempotencyStore;
import com.aptos.inventory.reservation.HotSkuQueue;
import com.aptos.inventory.reservation.ReservationService;
import com.aptos.inventory.reservation.StockLedger;
import com.aptos.inventory.web.ApiResponse;
import com.aptos.inventory.web.Json;
import com.aptos.inventory.web.Requests;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * POST /checkout as a saga: confirm reservation -> charge payment -> allocate -> confirm order.
 *
 * <p>Rules that keep it safe:
 * <ul>
 *   <li>Every step is one DB transaction that moves the order's status with a compare-and-set on
 *       (status, lease_owner). Only the replica holding the lease can move an order, and only from
 *       the state it last saw.</li>
 *   <li>The provider is never called inside a transaction, and PAYMENT_PENDING is committed before
 *       the call, so after a crash we know a charge may have been sent.</li>
 *   <li>Units are held on their nodes before payment, so allocation after payment cannot fail for
 *       lack of stock: a successful charge never needs a refund.</li>
 *   <li>The idempotent response is written in the same transaction as the state it reports.</li>
 * </ul>
 */
public final class CheckoutService {

    private static final String ENDPOINT = "POST /checkout";
    private static final String UNFINISHED = "'CREATED', 'PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAID'";
    private static final String RELEASE_LEASE = "lease_owner = NULL, lease_until = now()";

    record Order(UUID id, OrderStatus status, String leaseOwner, UUID reservationId, String idempotencyKey,
                 long amountMinor, String paymentToken) {
        Order with(OrderStatus next) {
            return new Order(id, next, leaseOwner, reservationId, idempotencyKey, amountMinor, paymentToken);
        }
    }

    /** orderId set: saga started. response set: finished early (e.g. out of stock). Both null: key already taken. */
    private record Start(UUID orderId, ApiResponse response) {
    }

    private final Db db;
    private final IdempotencyStore idempotency;
    private final ReservationService reservations;
    private final HotSkuQueue queue;
    private final PaymentGateway payments;
    private final String replicaId;
    private final int leaseSeconds;
    private final SagaHooks hooks;

    public CheckoutService(Db db, IdempotencyStore idempotency, ReservationService reservations, HotSkuQueue queue,
                           PaymentGateway payments, String replicaId, int leaseSeconds, SagaHooks hooks) {
        this.db = db;
        this.idempotency = idempotency;
        this.reservations = reservations;
        this.queue = queue;
        this.payments = payments;
        this.replicaId = replicaId;
        this.leaseSeconds = leaseSeconds;
        this.hooks = hooks;
    }

    public ApiResponse checkout(String key, String body) {
        try {
            Requests.requireIdempotencyKey(key);
            Requests.Checkout request = Requests.checkout(body);
            String hash = IdempotencyStore.hash(ENDPOINT, body);
            Start start = queue.execute(new HotSkuQueue.Job<Start>(
                    request.demand() == null ? List.of() : request.demand().keySet(),
                    c -> idempotency.claim(c, key, hash),
                    c -> begin(c, key, request),
                    new Start(null, null)));
            if (start.response() != null) {
                return start.response();
            }
            if (start.orderId() != null) {
                drive(start.orderId(), false);
            }
            // Whoever finished the saga (this request, or recovery on any replica) stored the response.
            return idempotency.await(key, hash);
        } catch (ApiResponse.Rejected e) {
            return e.response();
        }
    }

    /** Step 1, in the same transaction as the key claim: take ownership of the stock, create the order. */
    private Start begin(Connection c, String key, Requests.Checkout request) throws SQLException {
        UUID reservationId;
        if (request.reservationId() != null) {
            // The sweeper only touches HELD rows, so once this commits the hold cannot expire under us.
            int n = Db.update(c, "UPDATE reservations SET status = 'CHECKOUT', updated_at = now() "
                    + "WHERE id = ? AND status = 'HELD' AND expires_at > now()", request.reservationId());
            if (n == 0) {
                return finish(c, key, reservationProblem(c, request.reservationId()));
            }
            reservationId = request.reservationId();
        } else {
            ReservationService.Hold hold = reservations.hold(c, request.demand(), request.shipTo(), "CHECKOUT");
            if (!hold.ok()) {
                return finish(c, key, ReservationService.outOfStock(hold.plan()));
            }
            reservationId = hold.id();
        }
        long amount = Db.one(c, "SELECT COALESCE(SUM(l.qty * k.price_minor), 0)::bigint AS amount "
                        + "FROM reservation_lines l JOIN skus k ON k.sku = l.sku WHERE l.reservation_id = ?",
                rs -> rs.getLong("amount"), reservationId).orElseThrow();
        UUID orderId = UUID.randomUUID();
        Db.update(c, "INSERT INTO orders (id, reservation_id, idempotency_key, status, amount_minor, payment_token, "
                        + "lease_owner, lease_until) VALUES (?, ?, ?, 'CREATED', ?, ?, ?, now() + make_interval(secs => ?))",
                orderId, reservationId, key, amount, request.paymentToken(), replicaId, (double) leaseSeconds);
        event(c, orderId, OrderStatus.CREATED, "reservation " + reservationId);
        idempotency.attachOrder(c, key, orderId);
        return new Start(orderId, null);
    }

    private Start finish(Connection c, String key, ApiResponse response) throws SQLException {
        idempotency.complete(c, key, response);
        return new Start(null, response);
    }

    private static ApiResponse reservationProblem(Connection c, UUID reservationId) throws SQLException {
        Optional<String> state = Db.one(c, "SELECT CASE WHEN status = 'EXPIRED' OR (status = 'HELD' AND expires_at <= now()) "
                + "THEN 'EXPIRED' ELSE status END AS state FROM reservations WHERE id = ?", rs -> rs.getString("state"), reservationId);
        if (state.isEmpty()) {
            return ApiResponse.error(404, "RESERVATION_NOT_FOUND", "No reservation " + reservationId);
        }
        if (state.get().equals("EXPIRED")) {
            return ApiResponse.error(409, "RESERVATION_EXPIRED", "The hold expired; reserve again");
        }
        return ApiResponse.error(409, "RESERVATION_NOT_ACTIVE", "The reservation was already checked out or released");
    }

    // ------------------------------------------------------------------------------- saga driver

    /** Called by the recovery worker on whichever replica claimed the order's expired lease. */
    public void resume(UUID orderId) {
        drive(orderId, true);
    }

    /**
     * Advances the saga as far as it can go now. Stops when the order is finished, when this
     * replica no longer holds the lease, or (request path) when the payment outcome is unknown.
     */
    void drive(UUID orderId, boolean recovering) {
        while (true) {
            Order o = db.tx(c -> load(c, orderId));
            if (o == null || o.status().terminal() || !replicaId.equals(o.leaseOwner())) {
                return;
            }
            boolean advanced = switch (o.status()) {
                case CREATED -> pay(o);
                case PAYMENT_PENDING, PAYMENT_UNKNOWN -> recovering && reconcile(o);
                case PAID -> allocate(o);
                default -> false;
            };
            if (!advanced) {
                return;
            }
        }
    }

    private boolean pay(Order o) {
        hooks.after(o.id(), "created");
        if (!db.tx(c -> transition(c, o, OrderStatus.PAYMENT_PENDING, "attempts = attempts + 1", "calling provider"))) {
            return false;
        }
        hooks.after(o.id(), "payment-pending");
        Order pending = o.with(OrderStatus.PAYMENT_PENDING);
        PaymentGateway.Result result = payments.charge(o.id().toString(), o.amountMinor(), o.paymentToken());
        hooks.after(o.id(), "charge-returned");
        return switch (result) {
            case CHARGED -> db.tx(c -> transition(c, pending, OrderStatus.PAID, null, "charged"));
            case DECLINED -> db.tx(c -> finishFailed(c, pending, OrderStatus.PAYMENT_DECLINED, "declined by provider"));
            default -> db.tx(c -> markUnknown(c, pending, "charge outcome unknown (" + result + ")"));
        };
    }

    /**
     * Resolves PAYMENT_PENDING (we crashed around the call) and PAYMENT_UNKNOWN (the call timed out)
     * by asking the provider. If the provider has no record, we void the reference first, so a
     * charge still in flight is rejected instead of landing after we released the stock.
     */
    private boolean reconcile(Order o) {
        String ref = o.id().toString();
        PaymentGateway.Result seen = payments.lookup(ref);
        if (seen == PaymentGateway.Result.NOT_FOUND) {
            seen = payments.voidCharge(ref);
        }
        return switch (seen) {
            case CHARGED -> db.tx(c -> transition(c, o, OrderStatus.PAID, null, "reconciled: provider charged"));
            case DECLINED -> db.tx(c -> finishFailed(c, o, OrderStatus.PAYMENT_DECLINED, "reconciled: declined"));
            case VOIDED -> db.tx(c -> finishFailed(c, o, OrderStatus.PAYMENT_FAILED, "reconciled: never charged, voided"));
            default -> {
                db.tx(c -> retryLater(c, o));
                yield false;
            }
        };
    }

    /** Allocation + confirmation: one transaction, so an order is never half-allocated. */
    private boolean allocate(Order o) {
        hooks.after(o.id(), "paid");
        return db.tx(c -> {
            if (!transition(c, o, OrderStatus.CONFIRMED, RELEASE_LEASE, "allocated")) {
                return false;
            }
            int n = Db.update(c, "UPDATE reservations SET status = 'CONSUMED', updated_at = now() "
                    + "WHERE id = ? AND status = 'CHECKOUT'", o.reservationId());
            if (n != 1) {
                throw new IllegalStateException("reservation " + o.reservationId() + " is not in CHECKOUT");
            }
            StockLedger.commit(c, o.reservationId());
            Db.update(c, "INSERT INTO shipment_lines (order_id, node_id, sku, qty) "
                    + "SELECT ?, node_id, sku, qty FROM reservation_lines WHERE reservation_id = ?", o.id(), o.reservationId());
            idempotency.complete(c, o.idempotencyKey(), ApiResponse.of(201, confirmedBody(c, o)));
            return true;
        });
    }

    /** Compensation: undo exactly what was done before payment, i.e. give the held units back. */
    private boolean finishFailed(Connection c, Order o, OrderStatus status, String detail) throws SQLException {
        if (!transition(c, o, status, RELEASE_LEASE, detail)) {
            return false;
        }
        int n = Db.update(c, "UPDATE reservations SET status = 'RELEASED', updated_at = now() "
                + "WHERE id = ? AND status = 'CHECKOUT'", o.reservationId());
        if (n != 1) {
            throw new IllegalStateException("reservation " + o.reservationId() + " is not in CHECKOUT");
        }
        StockLedger.release(c, List.of(o.reservationId()));
        idempotency.complete(c, o.idempotencyKey(),
                ApiResponse.of(402, Json.obj("orderId", o.id().toString(), "status", status.name())));
        return true;
    }

    /** Neither success nor failure: keep the units held, answer 202, and let recovery reconcile. */
    private boolean markUnknown(Connection c, Order o, String detail) throws SQLException {
        if (!transition(c, o, OrderStatus.PAYMENT_UNKNOWN,
                RELEASE_LEASE + ", next_attempt_at = now() + interval '1 second'", detail)) {
            return false;
        }
        idempotency.complete(c, o.idempotencyKey(), ApiResponse.of(202, Json.obj(
                "orderId", o.id().toString(), "status", OrderStatus.PAYMENT_UNKNOWN.name(),
                "message", "Payment result unknown; poll GET /orders/" + o.id())));
        return true;
    }

    /** Provider unreachable while reconciling: back off (1, 2, 4 ... 30 s) and keep the units held. */
    private boolean retryLater(Connection c, Order o) throws SQLException {
        if (o.status() == OrderStatus.PAYMENT_PENDING) {
            return markUnknown(c, o, "provider unreachable during reconcile");
        }
        Db.update(c, "UPDATE orders SET attempts = attempts + 1, " + RELEASE_LEASE + ", updated_at = now(), "
                        + "next_attempt_at = now() + make_interval(secs => LEAST(power(2, LEAST(attempts, 5)), 30)) "
                        + "WHERE id = ? AND status = ? AND lease_owner = ?",
                o.id(), o.status().name(), replicaId);
        return false;
    }

    // ------------------------------------------------------------------------------- recovery

    /**
     * Claims unfinished orders whose lease has run out (their replica died, or they are waiting to
     * be reconciled). SKIP LOCKED lets every replica claim different orders at the same time.
     */
    public List<UUID> claimStuck(int limit) {
        return db.tx(c -> Db.query(c, "UPDATE orders SET lease_owner = ?, lease_until = now() + make_interval(secs => ?) "
                        + "WHERE id IN (SELECT id FROM orders WHERE status IN (" + UNFINISHED + ") "
                        + "AND lease_until <= now() AND next_attempt_at <= now() "
                        + "ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED) RETURNING id",
                rs -> UUID.fromString(rs.getString("id")), replicaId, (double) leaseSeconds, limit));
    }

    // ------------------------------------------------------------------------------- helpers

    private boolean transition(Connection c, Order o, OrderStatus to, String extraSet, String detail)
            throws SQLException {
        int n = Db.update(c, "UPDATE orders SET status = ?, updated_at = now()" + (extraSet == null ? "" : ", " + extraSet)
                + " WHERE id = ? AND status = ? AND lease_owner = ?", to.name(), o.id(), o.status().name(), replicaId);
        if (n == 1) {
            event(c, o.id(), to, detail);
        }
        return n == 1;
    }

    private void event(Connection c, UUID orderId, OrderStatus status, String detail) throws SQLException {
        Db.update(c, "INSERT INTO order_events (order_id, status, replica, detail) VALUES (?, ?, ?, ?)",
                orderId, status.name(), replicaId, detail);
    }

    private static Order load(Connection c, UUID orderId) throws SQLException {
        return Db.one(c, "SELECT id, status, lease_owner, reservation_id, idempotency_key, amount_minor, payment_token "
                        + "FROM orders WHERE id = ?",
                rs -> new Order(UUID.fromString(rs.getString("id")), OrderStatus.valueOf(rs.getString("status")),
                        rs.getString("lease_owner"), UUID.fromString(rs.getString("reservation_id")),
                        rs.getString("idempotency_key"), rs.getLong("amount_minor"), rs.getString("payment_token")),
                orderId).orElse(null);
    }

    private static Map<String, Object> confirmedBody(Connection c, Order o) throws SQLException {
        record Line(String nodeId, String sku, int qty) {
        }
        List<Line> lines = Db.query(c, "SELECT node_id, sku, qty FROM reservation_lines WHERE reservation_id = ? "
                + "ORDER BY node_id, sku", rs -> new Line(rs.getString("node_id"), rs.getString("sku"), rs.getInt("qty")),
                o.reservationId());
        Map<String, List<Map<String, Object>>> byNode = new LinkedHashMap<>();
        for (Line l : lines) {
            byNode.computeIfAbsent(l.nodeId(), n -> new ArrayList<>()).add(Json.obj("sku", l.sku(), "qty", l.qty()));
        }
        List<Map<String, Object>> shipments = new ArrayList<>();
        byNode.forEach((node, nodeLines) -> shipments.add(Json.obj("nodeId", node, "lines", nodeLines)));
        return Json.obj("orderId", o.id().toString(), "status", OrderStatus.CONFIRMED.name(),
                "amountMinor", o.amountMinor(), "shipments", shipments);
    }
}
