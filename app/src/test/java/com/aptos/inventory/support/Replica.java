package com.aptos.inventory.support;

import com.aptos.inventory.allocation.Allocator;
import com.aptos.inventory.db.Db;
import com.aptos.inventory.idempotency.IdempotencyStore;
import com.aptos.inventory.reservation.ExpirySweeper;
import com.aptos.inventory.reservation.ReservationService;

/**
 * One "replica": the same objects AppConfig wires, with its own replica id, sharing the database.
 * Two of these against one Postgres behave like the two containers in docker compose.
 */
public final class Replica {

    public final String id;
    public final ReservationService reservations;
    public final ExpirySweeper sweeper;

    public Replica(Db db, String id, int ttlSeconds) {
        this.id = id;
        IdempotencyStore idempotency = new IdempotencyStore(db, 30_000);
        this.reservations = new ReservationService(db, idempotency, new Allocator(), ttlSeconds);
        this.sweeper = new ExpirySweeper(db);
    }
}
