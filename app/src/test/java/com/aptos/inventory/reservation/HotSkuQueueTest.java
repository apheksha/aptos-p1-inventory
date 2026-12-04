package com.aptos.inventory.reservation;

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

/** The hot-SKU queue must keep every guarantee of the direct path while batching requests. */
class HotSkuQueueTest {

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
    }

    static String reserve(String sku) {
        return "{\"lines\":[{\"sku\":\"" + sku + "\",\"qty\":1}],\"shipTo\":{\"x\":0,\"y\":0}}";
    }

    @Test
    void lastUnitRaceThroughTheQueueSellsExactlyOne() throws Exception {
        for (int round = 0; round < 5; round++) {
            TestDb.sku(db, "HOT" + round, 100);
            TestDb.stock(db, "HOT" + round, "W1", 1, 0);
        }
        Replica.markHot(db, "HOT%", r1, r2);
        for (int round = 0; round < 5; round++) {
            String sku = "HOT" + round;
            List<Callable<ApiResponse>> calls = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                Replica r = i % 2 == 0 ? r1 : r2;
                String key = "hot-race-" + round + "-" + i;
                calls.add(() -> r.reservations.reserve(key, reserve(sku)));
            }
            List<ApiResponse> results = Concurrently.run(calls);
            assertEquals(1L, results.stream().filter(r -> r.status() == 201).count(), "round " + round);
            assertEquals(31L, results.stream().filter(r -> r.status() == 409).count(), "round " + round);
        }
        TestDb.assertInvariants(db);
    }

    @Test
    void requestsAreBatchedAndTheLedgerStaysExact() throws Exception {
        TestDb.sku(db, "HOT", 100);
        TestDb.stock(db, "HOT", "W1", 200, 0);
        TestDb.stock(db, "HOT", "W2", 100, 5);
        Replica.markHot(db, "HOT", r1, r2);
        List<Callable<ApiResponse>> calls = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            Replica r = i % 2 == 0 ? r1 : r2;
            String key = "hot-" + i;
            calls.add(() -> r.reservations.reserve(key, reserve("HOT")));
        }
        List<ApiResponse> results = Concurrently.run(calls);
        assertEquals(295L, results.stream().filter(r -> r.status() == 201).count(), "200 + (100 - 5 safety) units");
        assertEquals(105L, results.stream().filter(r -> r.status() == 409).count());
        int largest = Math.max((int) r1.hotSkus.stats().get("largestBatch"), (int) r2.hotSkus.stats().get("largestBatch"));
        assertTrue(largest > 1, "requests should have been batched, largest batch was " + largest);
        TestDb.assertInvariants(db);
    }

    @Test
    void duplicateKeysInsideOneBatchStillGiveOneOrder() throws Exception {
        TestDb.sku(db, "HOT", 100);
        TestDb.stock(db, "HOT", "W1", 50, 0);
        Replica.markHot(db, "HOT", r1, r2);
        String body = "{\"lines\":[{\"sku\":\"HOT\",\"qty\":1}],\"shipTo\":{\"x\":0,\"y\":0},\"paymentToken\":\"ok\"}";
        List<Callable<ApiResponse>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Replica r = i % 2 == 0 ? r1 : r2;
            calls.add(() -> r.checkout.checkout("same-key", body));
        }
        List<ApiResponse> results = Concurrently.run(calls);
        assertEquals(1, new HashSet<>(results).size(), results.toString());
        assertEquals(1L, TestDb.scalar(db, "SELECT count(*) FROM orders"));
        assertEquals(1, payments.charged().size());
        TestDb.assertInvariants(db);
    }

    @Test
    void aFailingRequestDoesNotFailTheRestOfItsBatch() throws Exception {
        TestDb.sku(db, "HOT", 100);
        TestDb.stock(db, "HOT", "W1", 50, 0);
        HotSkuQueue queue = r1.hotSkus;
        Replica.markHot(db, "HOT", r1);
        List<Callable<String>> calls = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String key = "job-" + i;
            boolean slow = i == 0;
            boolean broken = i == 7;
            calls.add(() -> {
                try {
                    return queue.execute(new HotSkuQueue.Job<String>(List.of("HOT"),
                            c -> Db.update(c, "INSERT INTO idempotency_keys (key, request_hash, status) "
                                    + "VALUES (?, 'h', 'COMPLETED')", key) == 1,
                            c -> {
                                if (slow) {
                                    pause(200); // lets the others pile up into one batch
                                }
                                if (broken) {
                                    throw new IllegalStateException("bad request");
                                }
                                return "ok";
                            },
                            "dup"));
                } catch (IllegalStateException e) {
                    return "failed";
                }
            });
        }
        List<String> results = Concurrently.run(calls);
        assertEquals(19L, results.stream().filter("ok"::equals).count(), results.toString());
        assertEquals(1L, results.stream().filter("failed"::equals).count());
        assertEquals(19L, TestDb.scalar(db, "SELECT count(*) FROM idempotency_keys"), "only the broken one rolled back");
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
