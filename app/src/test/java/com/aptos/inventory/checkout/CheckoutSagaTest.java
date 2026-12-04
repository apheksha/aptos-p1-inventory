package com.aptos.inventory.checkout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aptos.inventory.db.Db;
import com.aptos.inventory.support.FakePayments;
import com.aptos.inventory.support.Replica;
import com.aptos.inventory.support.TestDb;
import com.aptos.inventory.web.ApiResponse;
import com.aptos.inventory.web.Json;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CheckoutSagaTest {

    private Db db;
    private FakePayments payments;
    private Replica r1;
    private Replica r2;

    @BeforeEach
    void setUp() {
        db = TestDb.fresh();
        payments = new FakePayments();
        r1 = new Replica(db, payments, "r1");
        r2 = new Replica(db, payments, "r2");
        TestDb.node(db, "W1", "WAREHOUSE", 10, 0);
        TestDb.node(db, "W2", "WAREHOUSE", 40, 0);
        TestDb.sku(db, "A", 1250);
        TestDb.sku(db, "B", 300);
        TestDb.stock(db, "A", "W1", 10, 0);
        TestDb.stock(db, "B", "W1", 5, 0);
    }

    static String oneStep(String token) {
        return "{\"lines\":[{\"sku\":\"A\",\"qty\":2},{\"sku\":\"B\",\"qty\":1}],\"shipTo\":{\"x\":0,\"y\":0},"
                + "\"paymentToken\":\"" + token + "\"}";
    }

    static String field(ApiResponse r, String name) {
        try {
            return Json.MAPPER.readTree(r.body()).path(name).asText();
        } catch (Exception e) {
            throw new AssertionError("not JSON: " + r.body(), e);
        }
    }

    private String status(String orderId) {
        return TestDb.text(db, "SELECT status FROM orders WHERE id = ?::uuid", orderId);
    }

    @Test
    void successConfirmsSellsAndChargesExactlyTheOrderAmount() {
        ApiResponse r = r1.checkout.checkout("k1", oneStep("ok"));
        assertEquals(201, r.status(), r.body());
        String orderId = field(r, "orderId");
        assertEquals("CONFIRMED", field(r, "status"));
        assertEquals(0, TestDb.counts(db, "A", "W1")[0], "reserved");
        assertEquals(2, TestDb.counts(db, "A", "W1")[1], "sold");
        assertEquals(1, TestDb.counts(db, "B", "W1")[1], "sold");
        assertEquals(Map.of(orderId, 2L * 1250 + 300), payments.charged());
        assertEquals(2800L, TestDb.scalar(db, "SELECT amount_minor FROM orders"));
        TestDb.assertInvariants(db);
    }

    @Test
    void declineUndoesExactlyWhatWasDoneBeforeIt() {
        ApiResponse r = r1.checkout.checkout("k2", oneStep("decline"));
        assertEquals(402, r.status(), r.body());
        assertEquals("PAYMENT_DECLINED", field(r, "status"));
        int[] a = TestDb.counts(db, "A", "W1");
        assertEquals(0, a[0], "reserved");
        assertEquals(0, a[1], "sold");
        assertEquals(10, a[2], "available back to its prior level");
        assertEquals("RELEASED", TestDb.text(db, "SELECT status FROM reservations"));
        assertEquals(0L, TestDb.scalar(db, "SELECT count(*) FROM shipment_lines"), "no allocation made");
        assertTrue(payments.charged().isEmpty());
        TestDb.assertInvariants(db);
    }

    @Test
    void unknownPaymentHoldsStockUntilReconciledAsCharged() {
        ApiResponse r = r1.checkout.checkout("k3", oneStep("timeout-charged"));
        assertEquals(202, r.status(), r.body());
        assertEquals("PAYMENT_UNKNOWN", field(r, "status"));
        String orderId = field(r, "orderId");
        int[] held = TestDb.counts(db, "A", "W1");
        assertEquals(2, held[0], "units stay reserved: neither released nor sold");
        assertEquals(0, held[1]);

        r2.recoverUntilDone(db);
        assertEquals("CONFIRMED", status(orderId));
        assertEquals(2, TestDb.counts(db, "A", "W1")[1], "sold after reconcile");
        assertEquals(r, r1.checkout.checkout("k3", oneStep("timeout-charged")), "replay returns the original answer");
        assertEquals(Map.of(orderId, 2800L), payments.charged());
        TestDb.assertInvariants(db);
    }

    @Test
    void unknownPaymentThatNeverChargedIsVoidedThenReleased() {
        ApiResponse r = r1.checkout.checkout("k4", oneStep("timeout-not-charged"));
        assertEquals(202, r.status(), r.body());
        String orderId = field(r, "orderId");

        r2.recoverUntilDone(db);
        assertEquals("PAYMENT_FAILED", status(orderId));
        assertEquals("VOIDED", payments.status(orderId));
        assertEquals(10, TestDb.counts(db, "A", "W1")[2], "stock released");
        assertFalse(payments.lateCharge(orderId, 2800), "a charge arriving late must be rejected after the void");
        assertTrue(payments.charged().isEmpty());
        TestDb.assertInvariants(db);
    }

    @Test
    void providerOutageKeepsTheHoldUntilTheAnswerIsKnown() {
        ApiResponse r = r1.checkout.checkout("k5", oneStep("timeout-charged"));
        String orderId = field(r, "orderId");
        payments.setDown(true);
        Replica.expireAllLeases(db);
        r2.recoverOnce();
        assertEquals("PAYMENT_UNKNOWN", status(orderId));
        assertEquals(2, TestDb.counts(db, "A", "W1")[0], "still reserved while the provider is unreachable");

        payments.setDown(false);
        r2.recoverUntilDone(db);
        assertEquals("CONFIRMED", status(orderId));
        TestDb.assertInvariants(db);
    }

    @Test
    void twoStepCheckoutAndAReservationCannotBeBoughtTwice() {
        ApiResponse hold = r1.reservations.reserve("res-1",
                "{\"lines\":[{\"sku\":\"A\",\"qty\":1}],\"shipTo\":{\"x\":0,\"y\":0}}");
        assertEquals(201, hold.status(), hold.body());
        String reservationId = field(hold, "reservationId");
        String body = "{\"reservationId\":\"" + reservationId + "\",\"paymentToken\":\"ok\"}";

        assertEquals(201, r2.checkout.checkout("co-1", body).status());
        ApiResponse second = r1.checkout.checkout("co-2", body);
        assertEquals(409, second.status());
        assertTrue(second.body().contains("RESERVATION_NOT_ACTIVE"), second.body());
        assertEquals(1, TestDb.counts(db, "A", "W1")[1], "sold once");
        TestDb.assertInvariants(db);
    }
}
