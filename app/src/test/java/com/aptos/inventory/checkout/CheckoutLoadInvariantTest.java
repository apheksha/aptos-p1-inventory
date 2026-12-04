package com.aptos.inventory.checkout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aptos.inventory.db.Db;
import com.aptos.inventory.support.Concurrently;
import com.aptos.inventory.support.FakePayments;
import com.aptos.inventory.support.Replica;
import com.aptos.inventory.support.TestDb;
import com.aptos.inventory.web.ApiResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;

/** A small in-process version of the harness run: concurrency + random payment outcomes + recovery,
 * once on the direct path and once with every SKU going through the hot-SKU queues. */
class CheckoutLoadInvariantTest {

    @Test
    void concurrentCheckoutsOnTwoReplicasKeepStockAndMoneyConsistent() throws Exception {
        runLoad(false);
    }

    @Test
    void sameLoadThroughTheHotSkuQueuesStaysConsistent() throws Exception {
        runLoad(true);
    }

    private static void runLoad(boolean hotSkus) throws Exception {
        Db db = TestDb.fresh();
        FakePayments payments = new FakePayments();
        Replica r1 = new Replica(db, payments, "r1");
        Replica r2 = new Replica(db, payments, "r2");
        Random rnd = new Random(2026);
        String[] nodes = {"W1", "W2", "S1", "S2", "S3"};
        for (int i = 0; i < nodes.length; i++) {
            TestDb.node(db, nodes[i], nodes[i].startsWith("W") ? "WAREHOUSE" : "STORE", 10 * i, 5 * i);
        }
        for (int s = 0; s < 12; s++) {
            TestDb.sku(db, "K" + s, 100 + 37L * s);
            for (String n : nodes) {
                if (rnd.nextDouble() < 0.6) {
                    TestDb.stock(db, "K" + s, n, 1 + rnd.nextInt(4), n.startsWith("S") ? 1 : 0);
                }
            }
        }

        if (hotSkus) {
            Replica.markHot(db, "K%", r1, r2);
        }

        List<Callable<ApiResponse>> calls = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            int a = rnd.nextInt(12);
            int b = rnd.nextInt(12);
            String lines = "{\"sku\":\"K" + a + "\",\"qty\":" + (1 + rnd.nextInt(2)) + "}"
                    + (a == b ? "" : ",{\"sku\":\"K" + b + "\",\"qty\":1}");
            String body = "{\"lines\":[" + lines + "],\"shipTo\":{\"x\":" + rnd.nextInt(60) + ",\"y\":"
                    + rnd.nextInt(30) + "},\"paymentToken\":\"random\"}";
            Replica r = i % 2 == 0 ? r1 : r2;
            String key = "load-" + i;
            calls.add(() -> r.checkout.checkout(key, body));
        }
        List<ApiResponse> results = Concurrently.run(calls);
        Map<Integer, Integer> byStatus = new HashMap<>();
        results.forEach(r -> byStatus.merge(r.status(), 1, Integer::sum));
        assertTrue(Set.of(201, 202, 402, 409).containsAll(byStatus.keySet()), "unexpected statuses " + byStatus);
        assertTrue(byStatus.getOrDefault(409, 0) > 0, "stock should run out: " + byStatus);
        assertTrue(byStatus.getOrDefault(201, 0) > 0, "some orders should confirm: " + byStatus);

        r1.recoverUntilDone(db); // reconcile every PAYMENT_UNKNOWN

        TestDb.assertInvariants(db);
        assertEquals(0L, TestDb.scalar(db, "SELECT COALESCE(SUM(reserved), 0) FROM stock"), "nothing left reserved");

        // Money: the provider's successful charges are exactly the confirmed orders, amount for amount.
        Map<String, Long> confirmed = new HashMap<>();
        db.tx(c -> Db.query(c, "SELECT id::text AS id, amount_minor FROM orders WHERE status = 'CONFIRMED'",
                rs -> confirmed.put(rs.getString("id"), rs.getLong("amount_minor"))));
        assertEquals(confirmed, payments.charged());

        long ordersCreated = results.stream().filter(r -> r.status() != 409).count();
        assertEquals(ordersCreated, TestDb.scalar(db, "SELECT count(*) FROM orders"));
        assertEquals(0L, TestDb.scalar(db, "SELECT count(*) FROM idempotency_keys WHERE status <> 'COMPLETED'"));
    }
}
