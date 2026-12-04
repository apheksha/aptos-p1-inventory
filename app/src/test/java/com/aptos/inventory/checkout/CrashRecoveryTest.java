package com.aptos.inventory.checkout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aptos.inventory.db.Db;
import com.aptos.inventory.support.FakePayments;
import com.aptos.inventory.support.Replica;
import com.aptos.inventory.support.TestDb;
import com.aptos.inventory.web.ApiResponse;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A kill -9 leaves only what was committed. So every crash point is one of the persisted saga
 * states; for each one we stop the "dying" replica right there and check that a different
 * replica finishes the saga correctly, with no stock left reserved and no double charge.
 */
class CrashRecoveryTest {

    static final class SimulatedCrash extends RuntimeException {
        SimulatedCrash(String step) {
            super("simulated kill -9 after " + step);
        }
    }

    private static final String BODY = "{\"lines\":[{\"sku\":\"A\",\"qty\":2}],\"shipTo\":{\"x\":0,\"y\":0},"
            + "\"paymentToken\":\"ok\"}";

    private Db db;
    private FakePayments payments;
    private Replica survivor;

    @BeforeEach
    void setUp() {
        db = TestDb.fresh();
        payments = new FakePayments();
        survivor = new Replica(db, payments, "survivor");
        TestDb.node(db, "W1", "WAREHOUSE", 10, 0);
        TestDb.sku(db, "A", 700);
        TestDb.stock(db, "A", "W1", 10, 0);
    }

    private Replica dyingAt(String step) {
        return new Replica(db, payments, "dying", 300, (orderId, s) -> {
            if (s.equals(step)) {
                throw new SimulatedCrash(s);
            }
        });
    }

    private String orderStatus() {
        return TestDb.text(db, "SELECT status FROM orders");
    }

    @Test
    void crashAfterPaymentBeforeAllocationIsFinishedByTheOtherReplica() throws Exception {
        Replica dying = dyingAt("paid");
        assertThrows(SimulatedCrash.class, () -> dying.checkout.checkout("k-crash", BODY));
        assertEquals("PAID", orderStatus());
        assertEquals(2, TestDb.counts(db, "A", "W1")[0], "units still held, not lost");

        // The client retries on the surviving replica; it waits for the saga instead of starting a new one.
        ExecutorService client = Executors.newSingleThreadExecutor();
        try {
            Future<ApiResponse> retry = client.submit(() -> survivor.checkout.checkout("k-crash", BODY));
            Thread.sleep(300);
            assertFalse(retry.isDone(), "retry should wait for the first call's result");

            Replica.expireAllLeases(db); // the dead replica's lease runs out
            assertEquals(1, survivor.recoverOnce());
            ApiResponse r = retry.get(10, TimeUnit.SECONDS);
            assertEquals(201, r.status(), r.body());
        } finally {
            client.shutdownNow();
        }
        assertEquals("CONFIRMED", orderStatus());
        assertEquals("survivor", TestDb.text(db, "SELECT replica FROM order_events WHERE status = 'CONFIRMED'"));
        int[] a = TestDb.counts(db, "A", "W1");
        assertEquals(0, a[0], "no leaked reservation");
        assertEquals(2, a[1], "sold");
        assertEquals(1, payments.charged().size(), "charged exactly once");
        TestDb.assertInvariants(db);
    }

    @Test
    void crashAfterTheChargeBeforeItsResultWasRecorded() {
        Replica dying = dyingAt("charge-returned");
        assertThrows(SimulatedCrash.class, () -> dying.checkout.checkout("k-a", BODY));
        assertEquals("PAYMENT_PENDING", orderStatus());
        assertEquals(1, payments.charged().size(), "the provider did charge");

        survivor.recoverUntilDone(db);
        assertEquals("CONFIRMED", orderStatus(), "lookup finds the charge, so the order completes");
        assertEquals(1, payments.charged().size(), "and is not charged again");
        assertEquals(201, survivor.checkout.checkout("k-a", BODY).status());
        TestDb.assertInvariants(db);
    }

    @Test
    void crashBeforeTheProviderWasCalled() {
        Replica dying = dyingAt("payment-pending");
        assertThrows(SimulatedCrash.class, () -> dying.checkout.checkout("k-b", BODY));
        assertEquals("PAYMENT_PENDING", orderStatus());

        survivor.recoverUntilDone(db);
        assertEquals("PAYMENT_FAILED", orderStatus(), "never charged: void, release, fail");
        String orderId = TestDb.text(db, "SELECT id::text FROM orders");
        assertEquals("VOIDED", payments.status(orderId));
        assertEquals(10, TestDb.counts(db, "A", "W1")[2], "stock fully back");
        ApiResponse replay = survivor.checkout.checkout("k-b", BODY);
        assertEquals(402, replay.status());
        assertTrue(replay.body().contains("PAYMENT_FAILED"), replay.body());
        TestDb.assertInvariants(db);
    }

    @Test
    void crashRightAfterTheOrderWasCreated() {
        Replica dying = dyingAt("created");
        assertThrows(SimulatedCrash.class, () -> dying.checkout.checkout("k-c", BODY));
        assertEquals("CREATED", orderStatus());

        survivor.recoverUntilDone(db);
        assertEquals("CONFIRMED", orderStatus());
        assertEquals(1, payments.charged().size());
        TestDb.assertInvariants(db);
    }

    @Test
    void aReplicaThatLostItsLeaseCannotMoveTheOrder() {
        Replica dying = dyingAt("paid");
        assertThrows(SimulatedCrash.class, () -> dying.checkout.checkout("k-d", BODY));
        Replica.expireAllLeases(db);
        survivor.checkout.claimStuck(10); // survivor now owns the lease but has not acted yet

        // The old replica comes back to life and tries to continue: its compare-and-set must fail.
        Replica zombie = new Replica(db, payments, "dying");
        String orderId = TestDb.text(db, "SELECT id::text FROM orders");
        zombie.checkout.resume(java.util.UUID.fromString(orderId));
        assertEquals("PAID", orderStatus(), "zombie must not allocate");

        survivor.recoverUntilDone(db);
        assertEquals("CONFIRMED", orderStatus());
        assertEquals(2, TestDb.counts(db, "A", "W1")[1], "sold exactly once");
        TestDb.assertInvariants(db);
    }
}
