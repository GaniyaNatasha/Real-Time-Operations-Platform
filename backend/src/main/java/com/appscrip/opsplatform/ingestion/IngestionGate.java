package com.appscrip.opsplatform.ingestion;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Backpressure for event ingestion.
 *
 * At most max-concurrent events are stored at the same time. A request that cannot get a slot
 * within queue-timeout-ms is rejected with HTTP 429 + Retry-After instead of piling up threads
 * and database connections until the whole platform (including the dashboard) stalls.
 * Devices keep the event in their local buffer and retry with the SAME idempotency key, so a
 * rejection never loses data.
 *
 * max-concurrent must stay below the DB connection pool size (Hikari default 10) so the
 * dashboard and workers always have connections left.
 */
@Component
public class IngestionGate {

    private final int maxConcurrent;
    private final long waitMs;
    private final Semaphore permits;
    private final AtomicLong admitted = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();

    public IngestionGate(
        @Value("${ops.ingest.max-concurrent:8}") int maxConcurrent,
        @Value("${ops.ingest.queue-timeout-ms:300}") long waitMs
    ) {
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.waitMs = Math.max(0, waitMs);
        this.permits = new Semaphore(this.maxConcurrent, true);
    }

    /** @return true if the caller may proceed and MUST call {@link #leave()} afterwards. */
    public boolean tryEnter() {
        try {
            if (permits.tryAcquire(waitMs, TimeUnit.MILLISECONDS)) {
                admitted.incrementAndGet();
                return true;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        rejected.incrementAndGet();
        return false;
    }

    public void leave() {
        permits.release();
    }

    public int maxConcurrent() { return maxConcurrent; }
    public int inFlight() { return maxConcurrent - permits.availablePermits(); }
    public long admittedTotal() { return admitted.get(); }
    public long rejectedTotal() { return rejected.get(); }
}
