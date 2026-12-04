package com.aptos.inventory.reservation;

import com.aptos.inventory.allocation.Assignment;
import com.aptos.inventory.allocation.NodeStock;
import com.aptos.inventory.allocation.Point;
import com.aptos.inventory.db.Db;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * All writes to the stock table go through here.
 *
 * <p>Locking rule: stock rows are always locked in (sku, node_id) order, and only the rows of the
 * SKUs involved. Carts with different SKUs never wait for each other, there is no table-wide
 * lock, and two writers can never deadlock on stock rows.
 */
public final class StockLedger {

    private static final String RELEASE = "reserved = s.reserved - l.qty";
    private static final String COMMIT = "reserved = s.reserved - l.qty, sold = s.sold + l.qty";

    private StockLedger() {
    }

    /**
     * Nodes that can sell at least one of {@code skus} online, with what each can give.
     * With {@code lock}, the matching stock rows are locked FOR UPDATE until the transaction ends,
     * so the caller plans against numbers nobody else can change.
     */
    public static List<NodeStock> candidates(Connection c, Collection<String> skus, Point shipTo, boolean lock)
            throws SQLException {
        record Row(String sku, String nodeId, int usable, double x, double y) {
        }
        List<Object> args = new ArrayList<>(skus);
        List<Row> rows = Db.query(c,
                "SELECT s.sku, s.node_id, s.on_hand - s.reserved - s.sold - s.safety_stock AS usable, n.x_km, n.y_km "
                        + "FROM stock s JOIN nodes n ON n.id = s.node_id "
                        + "WHERE s.sku IN (" + Db.placeholders(skus.size()) + ") "
                        + "AND s.on_hand - s.reserved - s.sold - s.safety_stock > 0 "
                        + "ORDER BY s.sku, s.node_id" + (lock ? " FOR UPDATE OF s" : ""),
                rs -> new Row(rs.getString("sku"), rs.getString("node_id"), rs.getInt("usable"),
                        rs.getDouble("x_km"), rs.getDouble("y_km")),
                args.toArray());

        Map<String, Map<String, Integer>> usableByNode = new TreeMap<>();
        Map<String, Double> distance = new HashMap<>();
        for (Row r : rows) {
            usableByNode.computeIfAbsent(r.nodeId(), id -> new HashMap<>()).put(r.sku(), r.usable());
            distance.put(r.nodeId(), shipTo.distanceTo(r.x(), r.y()));
        }
        List<NodeStock> out = new ArrayList<>();
        usableByNode.forEach((node, usable) -> out.add(new NodeStock(node, distance.get(node), usable)));
        return out;
    }

    /** Locks every stock row of these SKUs in (sku, node) order. Used by HotSkuQueue before a batch. */
    public static void lock(Connection c, Collection<String> skus) throws SQLException {
        if (skus.isEmpty()) {
            return;
        }
        Db.query(c, "SELECT 1 FROM stock WHERE sku IN (" + Db.placeholders(skus.size()) + ") "
                + "ORDER BY sku, node_id FOR UPDATE", rs -> 1, skus.toArray());
    }

    /** Moves units from available to reserved. The rows must already be locked by candidates(lock=true). */
    public static void hold(Connection c, List<Assignment> assignments) throws SQLException {
        List<Assignment> sorted = new ArrayList<>(assignments);
        sorted.sort(Comparator.comparing(Assignment::sku).thenComparing(Assignment::nodeId));
        for (Assignment a : sorted) {
            int n = Db.update(c, "UPDATE stock SET reserved = reserved + ? WHERE sku = ? AND node_id = ?",
                    a.qty(), a.sku(), a.nodeId());
            if (n != 1) {
                throw new IllegalStateException("no stock row for " + a);
            }
        }
    }

    /** Returns the units held by these reservations to available stock. */
    public static void release(Connection c, Collection<UUID> reservationIds) throws SQLException {
        move(c, reservationIds, RELEASE);
    }

    /** Turns the units held by a reservation into sold units. */
    public static void commit(Connection c, UUID reservationId) throws SQLException {
        move(c, List.of(reservationId), COMMIT);
    }

    private static void move(Connection c, Collection<UUID> reservationIds, String assignment) throws SQLException {
        Object[] ids = reservationIds.toArray();
        String in = Db.placeholders(ids.length);
        // Lock in the global (sku, node) order first; the UPDATE ... FROM below has no defined order.
        Db.query(c, "SELECT s.sku FROM stock s JOIN reservation_lines l ON l.sku = s.sku AND l.node_id = s.node_id "
                + "WHERE l.reservation_id IN (" + in + ") ORDER BY s.sku, s.node_id FOR UPDATE OF s", rs -> 1, ids);
        Db.update(c, "UPDATE stock s SET " + assignment + " FROM (SELECT sku, node_id, SUM(qty) AS qty "
                + "FROM reservation_lines WHERE reservation_id IN (" + in + ") GROUP BY sku, node_id) l "
                + "WHERE s.sku = l.sku AND s.node_id = l.node_id", ids);
    }
}
