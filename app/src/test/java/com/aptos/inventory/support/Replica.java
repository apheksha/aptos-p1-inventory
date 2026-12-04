package com.aptos.inventory.support;

import com.aptos.inventory.allocation.Allocator;
import com.aptos.inventory.checkout.CheckoutService;
import com.aptos.inventory.checkout.PaymentGateway;
import com.aptos.inventory.checkout.SagaHooks;
import com.aptos.inventory.db.Db;
import com.aptos.inventory.idempotency.IdempotencyStore;
import com.aptos.inventory.reservation.ExpirySweeper;
import com.aptos.inventory.reservation.HotSkuQueue;
import com.aptos.inventory.reservation.ReservationService;
import java.util.List;
import java.util.UUID;

/**
 * One "replica": the same objects AppConfig wires, with its own replica id, sharing the database.
 * Two of these against one Postgres behave like the two containers in docker compose.
 */
public final class Replica {

    public final String id;
    public final ReservationService reservations;
    public final CheckoutService checkout;
    public final ExpirySweeper sweeper;
    public final HotSkuQueue hotSkus;

    public Replica(Db db, PaymentGateway payments, String id, int ttlSeconds, SagaHooks hooks) {
        this.id = id;
        IdempotencyStore idempotency = new IdempotencyStore(db, 30_000);
        Allocator allocator = new Allocator(200_000);
        this.hotSkus = new HotSkuQueue(db, 50);
        this.reservations = new ReservationService(idempotency, allocator, hotSkus, ttlSeconds);
        this.checkout = new CheckoutService(db, idempotency, reservations, hotSkus, payments, id, 15, hooks);
        this.sweeper = new ExpirySweeper(db);
    }

    public Replica(Db db, PaymentGateway payments, String id) {
        this(db, payments, id, 300, SagaHooks.NONE);
    }

    /** Marks SKUs hot in the database and makes this replica re-read the list (what the scheduler does). */
    public static void markHot(Db db, String skuPattern, Replica... replicas) {
        db.tx(c -> Db.update(c, "UPDATE skus SET hot = true WHERE sku LIKE ?", skuPattern));
        for (Replica r : replicas) {
            r.hotSkus.refreshHotSkus();
        }
    }

    /** One pass of the recovery loop, run inline. Returns how many sagas it claimed. */
    public int recoverOnce() {
        List<UUID> claimed = checkout.claimStuck(100);
        claimed.forEach(checkout::resume);
        return claimed.size();
    }

    /** Pretend the lease time has passed for every in-flight order (what a dead replica leaves behind). */
    public static void expireAllLeases(Db db) {
        db.tx(c -> Db.update(c, "UPDATE orders SET lease_until = now() - interval '1 second', "
                + "next_attempt_at = now() - interval '1 second' "
                + "WHERE status IN ('CREATED', 'PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAID')"));
    }

    /** Runs recovery (expiring leases each time) until no saga is left unfinished. */
    public void recoverUntilDone(Db db) {
        for (int i = 0; i < 50; i++) {
            expireAllLeases(db);
            recoverOnce();
            long open = TestDb.scalar(db, "SELECT count(*) FROM orders WHERE status IN "
                    + "('CREATED', 'PAYMENT_PENDING', 'PAYMENT_UNKNOWN', 'PAID')");
            if (open == 0) {
                return;
            }
        }
        throw new AssertionError("sagas still unfinished after 50 recovery passes");
    }
}
