package com.aptos.inventory.reservation;

import com.aptos.inventory.db.Db;
import java.util.List;
import java.util.UUID;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Returns expired cart holds to stock without anyone calling an API. Runs on every replica;
 * FOR UPDATE SKIP LOCKED lets them share the work, and the status filter means a hold is
 * released exactly once even if two sweepers and a checkout race for it.
 */
public final class ExpirySweeper {

    private static final System.Logger LOG = System.getLogger(ExpirySweeper.class.getName());
    static final int BATCH = 200;

    private final Db db;

    public ExpirySweeper(Db db) {
        this.db = db;
    }

    @Scheduled(fixedDelayString = "${app.sweep-interval-ms:1000}")
    public void sweep() {
        try {
            while (expireBatch() == BATCH) {
                // keep going until the backlog is cleared
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "expiry sweep failed; will retry", e);
        }
    }

    /** Expires up to BATCH due holds in one transaction. Returns how many it expired. */
    public int expireBatch() {
        return db.tx(c -> {
            List<UUID> due = Db.query(c, "SELECT id FROM reservations WHERE status = 'HELD' AND expires_at <= now() "
                    + "ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED", rs -> UUID.fromString(rs.getString("id")), BATCH);
            if (due.isEmpty()) {
                return 0;
            }
            StockLedger.release(c, due);
            Db.update(c, "UPDATE reservations SET status = 'EXPIRED', updated_at = now() WHERE id IN ("
                    + Db.placeholders(due.size()) + ")", due.toArray());
            return due.size();
        });
    }
}
