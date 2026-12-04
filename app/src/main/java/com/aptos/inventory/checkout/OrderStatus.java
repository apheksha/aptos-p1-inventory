package com.aptos.inventory.checkout;

/**
 * Persisted saga state. Every transition is one database transaction, so after a crash the
 * status alone says what has happened and what to do next.
 *
 * <pre>
 * CREATED ──► PAYMENT_PENDING ──► PAID ──► CONFIRMED
 *                  │   ▲            ▲
 *                  │   └─ (lookup)  │
 *                  ├──► PAYMENT_UNKNOWN ──► PAYMENT_FAILED   (provider never charged; hold released)
 *                  └──► PAYMENT_DECLINED                     (hold released)
 * </pre>
 */
public enum OrderStatus {
    /** Reservation is owned by this order; payment not attempted yet. */
    CREATED,
    /** About to call, or calling, the provider. After a crash this means "maybe charged". */
    PAYMENT_PENDING,
    /** Provider call timed out or failed: neither success nor failure. Reconciled by lookup. */
    PAYMENT_UNKNOWN,
    /** Charged; allocation (reserved -> sold) still to do. */
    PAID,
    CONFIRMED,
    PAYMENT_DECLINED,
    PAYMENT_FAILED;

    public boolean terminal() {
        return this == CONFIRMED || this == PAYMENT_DECLINED || this == PAYMENT_FAILED;
    }
}
