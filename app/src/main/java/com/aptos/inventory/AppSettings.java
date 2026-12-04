package com.aptos.inventory;

/**
 * Runtime settings (see application.yml for the environment variables).
 *
 * @param replicaId unique per process start, e.g. "app1-3f9a1c"; used as the saga lease owner
 */
public record AppSettings(String replicaId,
                          int reservationTtlSeconds,
                          int sagaLeaseSeconds,
                          String paymentBaseUrl,
                          int paymentTimeoutMillis,
                          long allocationSearchBudget,
                          long idempotencyWaitMillis) {
}
