package com.aptos.inventory.checkout;

import java.util.UUID;

/**
 * Test seam: called after each saga step. Tests throw from here to simulate a process dying at
 * that exact point (the persisted state is all that survives a real kill -9).
 */
@FunctionalInterface
public interface SagaHooks {

    SagaHooks NONE = (orderId, step) -> { };

    /** step is one of "created", "payment-pending", "charge-returned", "paid". */
    void after(UUID orderId, String step);
}
