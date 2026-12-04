package com.aptos.inventory.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aptos.inventory.db.Db;
import com.aptos.inventory.support.Concurrently;
import com.aptos.inventory.support.FakePayments;
import com.aptos.inventory.support.Replica;
import com.aptos.inventory.support.TestDb;
import com.aptos.inventory.web.ApiResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IdempotencyTest {

    private Db db;
    private FakePayments payments;
    private Replica r1;
    private Replica r2;

    private static final String BODY = "{\"lines\":[{\"sku\":\"A\",\"qty\":1}],\"shipTo\":{\"x\":0,\"y\":0},"
            + "\"paymentToken\":\"ok\"}";

    @BeforeEach
    void setUp() {
        db = TestDb.fresh();
        payments = new FakePayments();
        r1 = new Replica(db, payments, "r1");
        r2 = new Replica(db, payments, "r2");
        TestDb.node(db, "W1", "WAREHOUSE", 10, 0);
        TestDb.sku(db, "A", 1000);
        TestDb.stock(db, "A", "W1", 5, 0);
    }

    @Test
    void retriesInFlightOnBothReplicasGetOneOrderAndTheSameAnswer() throws Exception {
        List<Callable<ApiResponse>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Replica r = i % 2 == 0 ? r1 : r2;
            calls.add(() -> r.checkout.checkout("k-77", BODY));
        }
        List<ApiResponse> results = Concurrently.run(calls);
        assertEquals(1, new HashSet<>(results).size(), "every retry must see the same status and body: " + results);
        assertEquals(201, results.get(0).status());
        assertEquals(1L, TestDb.scalar(db, "SELECT count(*) FROM orders"));
        assertEquals(1, payments.charged().size(), "charged once");
        assertEquals(1, TestDb.counts(db, "A", "W1")[1], "sold once");
        TestDb.assertInvariants(db);
    }

    @Test
    void replayAfterCompletionIsByteIdenticalAndCreatesNothing() {
        ApiResponse first = r1.checkout.checkout("k-1", BODY);
        for (int i = 0; i < 5; i++) {
            assertEquals(first, (i % 2 == 0 ? r2 : r1).checkout.checkout("k-1", BODY));
        }
        assertEquals(1L, TestDb.scalar(db, "SELECT count(*) FROM orders"));
        assertEquals(1, payments.charged().size());
    }

    @Test
    void sameKeyWithADifferentBodyIsRejected() {
        r1.checkout.checkout("k-2", BODY);
        ApiResponse r = r2.checkout.checkout("k-2", BODY.replace("\"qty\":1", "\"qty\":2"));
        assertEquals(422, r.status());
        assertTrue(r.body().contains("IDEMPOTENCY_KEY_REUSED"), r.body());
        assertEquals(1L, TestDb.scalar(db, "SELECT count(*) FROM orders"));
    }

    @Test
    void missingKeyIsRejectedBeforeAnyWrite() {
        assertEquals(400, r1.checkout.checkout(null, BODY).status());
        assertEquals(400, r1.reservations.reserve(" ", BODY).status());
        assertEquals(0L, TestDb.scalar(db, "SELECT count(*) FROM idempotency_keys"));
        assertEquals(0, TestDb.counts(db, "A", "W1")[0]);
    }

    @Test
    void reservationReplayReturnsTheSameHold() throws Exception {
        String body = "{\"lines\":[{\"sku\":\"A\",\"qty\":2}],\"shipTo\":{\"x\":0,\"y\":0}}";
        List<ApiResponse> results = Concurrently.run(List.of(
                () -> r1.reservations.reserve("res-9", body), () -> r2.reservations.reserve("res-9", body),
                () -> r1.reservations.reserve("res-9", body), () -> r2.reservations.reserve("res-9", body)));
        assertEquals(1, new HashSet<>(results).size(), results.toString());
        assertEquals(1L, TestDb.scalar(db, "SELECT count(*) FROM reservations"));
        assertEquals(2, TestDb.counts(db, "A", "W1")[0], "held once");
    }

    @Test
    void anOutOfStockAnswerIsReplayedEvenAfterStockReturns() {
        String five = BODY.replace("\"qty\":1", "\"qty\":6");
        ApiResponse first = r1.checkout.checkout("k-oos", five);
        assertEquals(409, first.status());
        db.tx(c -> Db.update(c, "UPDATE stock SET on_hand = 50"));
        assertEquals(first, r2.checkout.checkout("k-oos", five), "a replay returns the original result");
        assertEquals(0L, TestDb.scalar(db, "SELECT count(*) FROM orders"));
    }
}
