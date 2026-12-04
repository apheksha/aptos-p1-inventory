package com.aptos.inventory.reservation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aptos.inventory.checkout.SagaHooks;
import com.aptos.inventory.db.Db;
import com.aptos.inventory.support.Concurrently;
import com.aptos.inventory.support.FakePayments;
import com.aptos.inventory.support.Replica;
import com.aptos.inventory.support.TestDb;
import com.aptos.inventory.web.ApiResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReservationConcurrencyTest {

    private Db db;
    private Replica r1;
    private Replica r2;

    @BeforeEach
    void setUp() {
        db = TestDb.fresh();
        FakePayments payments = new FakePayments();
        r1 = new Replica(db, payments, "r1", 1, SagaHooks.NONE);
        r2 = new Replica(db, payments, "r2", 1, SagaHooks.NONE);
        TestDb.node(db, "W1", "WAREHOUSE", 10, 0);
        TestDb.node(db, "S7", "STORE", 5, 0);
        TestDb.node(db, "W2", "WAREHOUSE", 40, 0);
    }

    static String body(String sku, int qty) {
        return "{\"lines\":[{\"sku\":\"" + sku + "\",\"qty\":" + qty + "}],\"shipTo\":{\"x\":0,\"y\":0}}";
    }

    @Test
    void lastUnitRaceAcrossTwoReplicasSellsExactlyOne() throws Exception {
        for (int round = 0; round < 10; round++) {
            String sku = "B" + round;
            TestDb.sku(db, sku, 999);
            TestDb.stock(db, sku, "W1", 1, 0);
            List<Callable<ApiResponse>> calls = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                Replica r = i % 2 == 0 ? r1 : r2;
                String key = "race-" + round + "-" + i;
                calls.add(() -> r.reservations.reserve(key, body(sku, 1)));
            }
            List<ApiResponse> results = Concurrently.run(calls);
            long created = results.stream().filter(r -> r.status() == 201).count();
            long outOfStock = results.stream().filter(r -> r.status() == 409 && r.body().contains("OUT_OF_STOCK")).count();
            assertEquals(1L, created, "round " + round);
            assertEquals(31L, outOfStock, "round " + round);
            assertEquals(1, TestDb.counts(db, sku, "W1")[0], "reserved");
        }
        TestDb.assertInvariants(db);
    }

    @Test
    void noOversellUnderHeavyContention() throws Exception {
        String[] nodes = {"W1", "S7", "W2"};
        for (int s = 0; s < 8; s++) {
            TestDb.sku(db, "K" + s, 100);
            for (String n : nodes) {
                TestDb.stock(db, "K" + s, n, 6, n.startsWith("S") ? 2 : 0);
            }
        }
        Random rnd = new Random(1);
        List<Callable<ApiResponse>> calls = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            int a = rnd.nextInt(8);
            int b = (a + 1 + rnd.nextInt(7)) % 8;
            String body = "{\"lines\":[{\"sku\":\"K" + a + "\",\"qty\":" + (1 + rnd.nextInt(3)) + "},{\"sku\":\"K" + b
                    + "\",\"qty\":" + (1 + rnd.nextInt(2)) + "}],\"shipTo\":{\"x\":" + rnd.nextInt(50) + ",\"y\":0}}";
            Replica r = i % 2 == 0 ? r1 : r2;
            String key = "load-" + i;
            calls.add(() -> r.reservations.reserve(key, body));
        }
        List<ApiResponse> results = Concurrently.run(calls);
        assertTrue(results.stream().allMatch(r -> r.status() == 201 || r.status() == 409), "only 201/409 expected");
        assertTrue(results.stream().anyMatch(r -> r.status() == 409), "test should exhaust stock");
        // Sellable per SKU is 6 + 4 + 6 = 16; the CHECK constraint and the ledger must agree.
        long overSafety = TestDb.scalar(db, "SELECT count(*) FROM stock WHERE reserved + sold > on_hand - safety_stock");
        assertEquals(0L, overSafety);
        TestDb.assertInvariants(db);
    }

    @Test
    void holdsExpireWithoutAnApiCallAndAreReleasedExactlyOnce() throws Exception {
        TestDb.sku(db, "A", 500);
        TestDb.stock(db, "A", "W1", 10, 0);
        ApiResponse r = r1.reservations.reserve("hold-1", body("A", 3));
        assertEquals(201, r.status(), r.body());
        int[] now = TestDb.counts(db, "A", "W1");
        assertEquals(3, now[0], "reserved");
        assertEquals(7, now[2], "available");

        Thread.sleep(1300); // ttl is 1 second in this test
        // Both replicas' sweepers run at the same moment; SKIP LOCKED + status check = released once.
        Concurrently.run(List.of(() -> r1.sweeper.expireBatch(), () -> r2.sweeper.expireBatch()));
        int[] after = TestDb.counts(db, "A", "W1");
        assertEquals(0, after[0], "reserved");
        assertEquals(10, after[2], "available");
        assertEquals("EXPIRED", TestDb.text(db, "SELECT status FROM reservations"));
        TestDb.assertInvariants(db);
    }

    @Test
    void expiredHoldCannotBeCheckedOut() throws Exception {
        TestDb.sku(db, "A", 500);
        TestDb.stock(db, "A", "W1", 10, 0);
        String id = idOf(r1.reservations.reserve("hold-2", body("A", 1)).body());
        Thread.sleep(1300);
        ApiResponse r = r2.checkout.checkout("co-2", "{\"reservationId\":\"" + id + "\",\"paymentToken\":\"ok\"}");
        assertEquals(409, r.status());
        assertTrue(r.body().contains("RESERVATION_EXPIRED"), r.body());
        assertEquals(0L, TestDb.scalar(db, "SELECT count(*) FROM orders"));
    }

    @Test
    void safetyStockIsNeverSoldOnline() {
        TestDb.sku(db, "A", 500);
        TestDb.stock(db, "A", "S7", 3, 2);   // only 1 sellable online
        TestDb.stock(db, "A", "W1", 5, 0);
        ApiResponse r = r1.reservations.reserve("safe-1", body("A", 2));
        assertEquals(201, r.status(), r.body());
        assertTrue(TestDb.counts(db, "A", "S7")[0] <= 1, "S7 may give at most its 1 unit above safety stock");

        TestDb.sku(db, "Z", 500);
        TestDb.stock(db, "Z", "S7", 3, 2);
        ApiResponse z = r1.reservations.reserve("safe-2", body("Z", 2));
        assertEquals(409, z.status(), "2 units would dip into safety stock");
        TestDb.assertInvariants(db);
    }

    static String idOf(String json) {
        int i = json.indexOf("\"reservationId\":\"") + 17;
        return json.substring(i, i + 36);
    }

}
