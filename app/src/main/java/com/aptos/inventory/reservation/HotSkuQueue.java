package com.aptos.inventory.reservation;

import com.aptos.inventory.db.Db;
import com.aptos.inventory.web.Json;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Hot-SKU handling: a queue per hot SKU on each replica, drained in batches.
 *
 * <p>Without it, every buyer of a hot SKU takes the same stock row locks, does its work and
 * commits before the next buyer can start, so one SKU gets one commit at a time. With it, one
 * worker per hot SKU takes everything that queued up while its previous batch ran and does it in
 * ONE transaction: claim every Idempotency-Key, lock the SKUs' stock rows once in (sku, node)
 * order, then run each request. Same SQL, same locks, same CHECK constraint; only one lock
 * hand-off and one commit per batch instead of per request.
 *
 * <p>Batches form only under load (a lone request runs at once), so nothing waits on a timer.
 * If a batch fails, its requests are retried one transaction each, so one bad request cannot
 * fail the others. SKUs are marked hot in the database (skus.hot) and re-read every few seconds.
 */
public final class HotSkuQueue implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(HotSkuQueue.class.getName());

    /**
     * One request's transaction, split in two so a batch can claim every key before it takes
     * any stock lock.
     *
     * @param claim          claims the Idempotency-Key; false if an earlier request owns it
     * @param run            the rest of the request, run after the stock rows are locked
     * @param alreadyClaimed what to return when claim was false
     */
    public record Job<T>(Collection<String> skus, Db.Work<Boolean> claim, Db.Work<T> run, T alreadyClaimed) {
    }

    private record Pending(Job<?> job, CompletableFuture<Object> result) {
    }

    private final Db db;
    private final int maxBatch;
    private final Map<String, LinkedBlockingQueue<Pending>> queues = new ConcurrentHashMap<>();
    private final List<Thread> workers = new CopyOnWriteArrayList<>();
    private final AtomicLong batches = new AtomicLong();
    private final AtomicLong batchedRequests = new AtomicLong();
    private final AtomicInteger largestBatch = new AtomicInteger();
    private volatile Set<String> hot = Set.of();
    private volatile boolean closed;

    public HotSkuQueue(Db db, int maxBatch) {
        this.db = db;
        this.maxBatch = maxBatch;
    }

    /** Runs the job: through its SKU's queue if the cart has a hot SKU, otherwise directly. */
    @SuppressWarnings("unchecked")
    public <T> T execute(Job<T> job) {
        String queueKey = null;
        for (String sku : new TreeSet<>(job.skus())) {
            if (hot.contains(sku)) {
                queueKey = sku; // carts sharing their first hot SKU share a queue
                break;
            }
        }
        if (queueKey == null) {
            return (T) runBatch(List.of(job)).get(0);
        }
        Pending pending = new Pending(job, new CompletableFuture<>());
        queues.computeIfAbsent(queueKey, this::startWorker).add(pending);
        try {
            return (T) pending.result().join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            if (e.getCause() instanceof Error err) {
                throw err;
            }
            throw e;
        }
    }

    /** One transaction for all jobs: claim every key, lock the union of SKUs in order, run each job. */
    List<Object> runBatch(List<? extends Job<?>> jobs) {
        return db.tx(c -> {
            boolean[] claimed = new boolean[jobs.size()];
            Set<String> skus = new TreeSet<>();
            for (int i = 0; i < jobs.size(); i++) {
                claimed[i] = jobs.get(i).claim().run(c);
                if (claimed[i]) {
                    skus.addAll(jobs.get(i).skus());
                }
            }
            StockLedger.lock(c, skus);
            List<Object> results = new ArrayList<>(jobs.size());
            for (int i = 0; i < jobs.size(); i++) {
                results.add(claimed[i] ? jobs.get(i).run().run(c) : jobs.get(i).alreadyClaimed());
            }
            return results;
        });
    }

    @Scheduled(fixedDelayString = "${app.hot-sku-refresh-ms:5000}")
    public void refreshHotSkus() {
        try {
            hot = Set.copyOf(db.tx(c -> Db.query(c, "SELECT sku FROM skus WHERE hot", rs -> rs.getString("sku"))));
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "could not refresh hot SKUs; keeping the previous list", e);
        }
    }

    /** For GET /stats/hot-sku-queue: shows the batching is really happening. */
    public Map<String, Object> stats() {
        long b = batches.get();
        long r = batchedRequests.get();
        return Json.obj("hotSkus", hot.size(), "queues", queues.size(), "batches", b, "requests", r,
                "averageBatch", b == 0 ? 0 : Math.round(10.0 * r / b) / 10.0, "largestBatch", largestBatch.get());
    }

    @Override
    public void close() {
        closed = true;
        workers.forEach(Thread::interrupt);
    }

    private LinkedBlockingQueue<Pending> startWorker(String sku) {
        LinkedBlockingQueue<Pending> queue = new LinkedBlockingQueue<>();
        Thread worker = new Thread(() -> drain(queue), "hot-sku-" + sku);
        worker.setDaemon(true);
        workers.add(worker);
        worker.start();
        return queue;
    }

    private void drain(LinkedBlockingQueue<Pending> queue) {
        while (!closed) {
            List<Pending> batch = new ArrayList<>();
            try {
                batch.add(queue.take());
            } catch (InterruptedException e) {
                return;
            }
            queue.drainTo(batch, maxBatch - 1); // everything that arrived while the last batch ran
            runAndComplete(batch);
        }
    }

    private void runAndComplete(List<Pending> batch) {
        try {
            List<Object> results = runBatch(batch.stream().map(Pending::job).toList());
            batches.incrementAndGet();
            batchedRequests.addAndGet(batch.size());
            largestBatch.accumulateAndGet(batch.size(), Math::max);
            for (int i = 0; i < batch.size(); i++) {
                batch.get(i).result().complete(results.get(i));
            }
        } catch (RuntimeException | Error e) {
            if (batch.size() == 1) {
                batch.get(0).result().completeExceptionally(e);
                return;
            }
            for (Pending p : batch) {
                runAndComplete(List.of(p)); // isolate the request that failed
            }
        }
    }
}
