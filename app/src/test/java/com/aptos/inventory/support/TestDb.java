package com.aptos.inventory.support;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aptos.inventory.db.Db;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * Real Postgres for tests (no mocks for the database: the hard core lives in SQL).
 * Defaults to the compose database; override with TEST_DB_URL / TEST_DB_USER / TEST_DB_PASSWORD.
 */
public final class TestDb {

    private static final String URL = env("TEST_DB_URL", "jdbc:postgresql://localhost:55432/inventory_test");
    private static final String USER = env("TEST_DB_USER", "inventory");
    private static final String PASSWORD = env("TEST_DB_PASSWORD", "inventory");

    /** The Flyway migrations, applied in order (Flyway itself does this in the app). */
    private static final List<String> MIGRATIONS = List.of("V1__init.sql", "V2__hot_skus.sql");

    private TestDb() {
    }

    /** Drops everything, applies the Flyway migrations, and returns a Db on the empty schema. */
    public static Db fresh() {
        DataSource ds = new SimpleDataSource();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;");
            for (String migration : MIGRATIONS) {
                st.execute(resource("/db/migration/" + migration));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot reset test database at " + URL, e);
        }
        return new Db(ds);
    }

    public static void node(Db db, String id, String kind, double x, double y) {
        db.tx(c -> Db.update(c, "INSERT INTO nodes (id, kind, x_km, y_km) VALUES (?, ?, ?, ?)", id, kind, x, y));
    }

    public static void sku(Db db, String sku, long priceMinor) {
        db.tx(c -> Db.update(c, "INSERT INTO skus (sku, price_minor) VALUES (?, ?)", sku, priceMinor));
    }

    public static void stock(Db db, String sku, String nodeId, int onHand, int safety) {
        db.tx(c -> Db.update(c, "INSERT INTO stock (sku, node_id, on_hand, safety_stock) VALUES (?, ?, ?, ?)",
                sku, nodeId, onHand, safety));
    }

    public static long scalar(Db db, String sql, Object... args) {
        return db.tx(c -> Db.one(c, sql, rs -> rs.getLong(1), args).orElseThrow());
    }

    public static String text(Db db, String sql, Object... args) {
        return db.tx(c -> Db.one(c, sql, rs -> rs.getString(1), args).orElse(null));
    }

    /** reserved / sold / available at one node. */
    public static int[] counts(Db db, String sku, String nodeId) {
        return db.tx(c -> Db.one(c, "SELECT reserved, sold, on_hand - reserved - sold AS available FROM stock "
                        + "WHERE sku = ? AND node_id = ?",
                rs -> new int[]{rs.getInt("reserved"), rs.getInt("sold"), rs.getInt("available")}, sku, nodeId).orElseThrow());
    }

    /** The same invariants the harness checks, asserted directly against the tables. */
    public static void assertInvariants(Db db) {
        List<String> stockProblems = db.tx(c -> Db.query(c, """
                SELECT s.sku || '@' || s.node_id || ' reserved=' || s.reserved || ' holds=' || COALESCE(h.qty, 0)
                       || ' sold=' || s.sold || ' shipped=' || COALESCE(sh.qty, 0) || ' onHand=' || s.on_hand
                       || ' safety=' || s.safety_stock
                FROM stock s
                LEFT JOIN (SELECT l.sku, l.node_id, SUM(l.qty) AS qty FROM reservation_lines l
                           JOIN reservations r ON r.id = l.reservation_id
                           WHERE r.status IN ('HELD', 'CHECKOUT') GROUP BY l.sku, l.node_id) h
                       ON h.sku = s.sku AND h.node_id = s.node_id
                LEFT JOIN (SELECT sku, node_id, SUM(qty) AS qty FROM shipment_lines GROUP BY sku, node_id) sh
                       ON sh.sku = s.sku AND sh.node_id = s.node_id
                WHERE s.reserved <> COALESCE(h.qty, 0)
                   OR s.sold <> COALESCE(sh.qty, 0)
                   OR s.reserved + s.sold > GREATEST(s.on_hand - s.safety_stock, 0)
                """, rs -> rs.getString(1)));
        assertTrue(stockProblems.isEmpty(), "stock ledger broken: " + stockProblems);

        List<String> orderProblems = db.tx(c -> Db.query(c, """
                SELECT o.id || ' ' || o.status FROM orders o
                LEFT JOIN (SELECT order_id, SUM(qty) AS qty FROM shipment_lines GROUP BY order_id) sh ON sh.order_id = o.id
                JOIN (SELECT reservation_id, SUM(qty) AS qty FROM reservation_lines GROUP BY reservation_id) rl
                     ON rl.reservation_id = o.reservation_id
                WHERE (o.status = 'CONFIRMED' AND COALESCE(sh.qty, 0) <> rl.qty)
                   OR (o.status <> 'CONFIRMED' AND sh.qty IS NOT NULL)
                """, rs -> rs.getString(1)));
        assertTrue(orderProblems.isEmpty(), "orders and shipments disagree: " + orderProblems);
    }

    private static String resource(String path) {
        try (InputStream in = TestDb.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException(path + " not on classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    /** Unpooled DataSource: one physical connection per transaction is fine for tests. */
    private static final class SimpleDataSource implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(URL, USER, PASSWORD); }
        @Override public Connection getConnection(String u, String p) throws SQLException { return DriverManager.getConnection(URL, u, p); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
