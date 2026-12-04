package com.aptos.inventory.checkout;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Answers "who resumes the saga after a crash?": every replica runs this loop. It claims orders
 * whose lease expired (a dead replica's in-flight sagas, and PAYMENT_UNKNOWN orders due for
 * reconciliation) and drives them to the end.
 */
public final class SagaRecoveryWorker implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(SagaRecoveryWorker.class.getName());
    private static final int BATCH = 50;

    private final CheckoutService checkout;
    private final ExecutorService pool = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "saga-recovery");
        t.setDaemon(true);
        return t;
    });

    public SagaRecoveryWorker(CheckoutService checkout) {
        this.checkout = checkout;
    }

    @Scheduled(fixedDelayString = "${app.recovery-interval-ms:500}")
    public void recover() {
        List<Future<?>> running = new ArrayList<>();
        try {
            for (UUID id : checkout.claimStuck(BATCH)) {
                running.add(pool.submit(() -> checkout.resume(id)));
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "claiming stuck sagas failed; will retry", e);
        }
        for (Future<?> f : running) {
            try {
                f.get();
            } catch (ExecutionException e) {
                // The lease will expire again and another pass (on any replica) will retry it.
                LOG.log(System.Logger.Level.WARNING, "saga recovery step failed; will retry", e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
