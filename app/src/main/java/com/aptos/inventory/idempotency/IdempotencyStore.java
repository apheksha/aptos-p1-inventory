package com.aptos.inventory.idempotency;

import com.aptos.inventory.db.Db;
import com.aptos.inventory.web.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Idempotency-Key ledger.
 *
 * <p>claim() inserts the key inside the caller's transaction. If another request is inserting the
 * same key, Postgres makes this insert wait on the unique index until that transaction ends, so a
 * concurrent replay waits for the first call for free. complete() stores the response in the same
 * transaction as the state change it describes, so response and state can never disagree.
 */
public final class IdempotencyStore {

    private record Stored(String requestHash, String status, int code, String body) {
    }

    private final Db db;
    private final long waitMillis;

    public IdempotencyStore(Db db, long waitMillis) {
        this.db = db;
        this.waitMillis = waitMillis;
    }

    /** Key + endpoint + exact body. Reusing a key with a different body is rejected. */
    public static String hash(String endpoint, String body) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(endpoint.getBytes(StandardCharsets.UTF_8));
            sha.update((byte) '\n');
            sha.update(body.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** True if this request now owns the key; false if an earlier request already has it. */
    public boolean claim(Connection c, String key, String requestHash) throws SQLException {
        return Db.update(c, "INSERT INTO idempotency_keys (key, request_hash, status) VALUES (?, ?, 'IN_PROGRESS') "
                + "ON CONFLICT (key) DO NOTHING", key, requestHash) == 1;
    }

    public void attachOrder(Connection c, String key, UUID orderId) throws SQLException {
        Db.update(c, "UPDATE idempotency_keys SET order_id = ? WHERE key = ?", orderId, key);
    }

    /** Stores the response unless one is already stored: the first response is the one replayed forever. */
    public void complete(Connection c, String key, ApiResponse response) throws SQLException {
        Db.update(c, "UPDATE idempotency_keys SET status = 'COMPLETED', response_code = ?, response_body = ?, "
                + "completed_at = now() WHERE key = ? AND status = 'IN_PROGRESS'", response.status(), response.body(), key);
    }

    /**
     * Returns the stored response for a key, polling while the first request is still running
     * (including while another replica's saga recovery finishes it after a crash).
     */
    public ApiResponse await(String key, String requestHash) {
        long deadline = System.nanoTime() + waitMillis * 1_000_000L;
        long pause = 10;
        while (true) {
            Optional<Stored> stored = db.tx(c -> Db.one(c,
                    "SELECT request_hash, status, response_code, response_body FROM idempotency_keys WHERE key = ?",
                    rs -> new Stored(rs.getString("request_hash"), rs.getString("status"),
                            rs.getInt("response_code"), rs.getString("response_body")), key));
            if (stored.isEmpty()) {
                throw new IllegalStateException("idempotency key vanished: " + key);
            }
            Stored s = stored.get();
            if (!s.requestHash().equals(requestHash)) {
                return ApiResponse.error(422, "IDEMPOTENCY_KEY_REUSED",
                        "This Idempotency-Key was already used with a different request");
            }
            if (s.status().equals("COMPLETED")) {
                return new ApiResponse(s.code(), s.body());
            }
            if (System.nanoTime() > deadline) {
                return ApiResponse.error(409, "REQUEST_IN_PROGRESS",
                        "The first request with this key is still running; retry with the same key");
            }
            try {
                Thread.sleep(pause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for " + key, e);
            }
            pause = Math.min(pause * 2, 200);
        }
    }
}
