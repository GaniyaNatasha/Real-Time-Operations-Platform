package com.appscrip.opsplatform.realtime;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Pushes "something changed" notifications to dashboards over Server-Sent Events.
 *
 * Design choices:
 *  - The message is a small hint, not the data. Clients re-fetch state through the normal REST
 *    API. This keeps one source of truth, and means a client that missed messages while
 *    disconnected only needs to re-fetch after reconnecting (EventSource reconnects by itself).
 *  - publishAfterCommit() waits for the database commit, so a client that re-fetches immediately
 *    always sees the change.
 *  - Sending happens on a dedicated thread, so a slow browser can never stall event ingestion.
 *  - EVENT_INGESTED messages are coalesced: a burst of thousands of events produces at most one
 *    push per COALESCE_MS window.
 *  - A periodic comment keeps idle connections alive through proxies and load balancers.
 */
@Component
public class LiveIncidentBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(LiveIncidentBroadcaster.class);
    private static final long DEFAULT_TIMEOUT_MS = 30L * 60L * 1000L;
    private static final int MAX_RECENT_EVENTS = 50;
    private static final long COALESCE_MS = 250;

    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final Deque<StreamEvent> recentEvents = new ArrayDeque<>();
    private final AtomicBoolean ingestPushScheduled = new AtomicBoolean(false);
    private final ScheduledExecutorService sender = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-sender");
        t.setDaemon(true);
        return t;
    });

    public record StreamEvent(
            String eventType,
            Long incidentId,
            String status,
            String deviceCode,
            Long eventId,
            Instant emittedAt
    ) {}

    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(DEFAULT_TIMEOUT_MS);
        emitters.add(emitter);

        Runnable cleanup = () -> emitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        try {
            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(new StreamEvent("CONNECTED", null, "READY", null, null, Instant.now())));
        } catch (IOException ex) {
            cleanup.run();
        }
        return emitter;
    }

    public void publish(String eventType, Long incidentId, String status) {
        publish(eventType, incidentId, status, null, null);
    }

    public void publish(String eventType, Long incidentId, String status, String deviceCode, Long eventId) {
        StreamEvent payload = new StreamEvent(eventType, incidentId, status, deviceCode, eventId, Instant.now());
        synchronized (recentEvents) {
            if (recentEvents.size() >= MAX_RECENT_EVENTS) {
                recentEvents.removeFirst();
            }
            recentEvents.addLast(payload);
        }

        if ("EVENT_INGESTED".equals(eventType)) {
            // Trailing-edge coalescing: the first event in a window schedules one push,
            // the rest of the burst rides along with it.
            if (ingestPushScheduled.compareAndSet(false, true)) {
                sender.schedule(() -> {
                    ingestPushScheduled.set(false);
                    broadcast(payload);
                }, COALESCE_MS, TimeUnit.MILLISECONDS);
            }
            return;
        }
        sender.execute(() -> broadcast(payload));
    }

    /** Publishes once the surrounding transaction has committed (or immediately if there is none). */
    public void publishAfterCommit(String eventType, Long incidentId, String status) {
        publishAfterCommit(eventType, incidentId, status, null, null);
    }

    public void publishAfterCommit(
            String eventType, Long incidentId, String status, String deviceCode, Long eventId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish(eventType, incidentId, status, deviceCode, eventId);
                }
            });
        } else {
            publish(eventType, incidentId, status, deviceCode, eventId);
        }
    }

    private void broadcast(StreamEvent payload) {
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name("ops").data(payload));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
                try {
                    emitter.completeWithError(ex);
                } catch (RuntimeException ignored) {
                    // already closed
                }
            }
        }
    }

    @Scheduled(fixedRate = 15000)
    public void heartbeat() {
        sender.execute(() -> {
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (IOException | IllegalStateException ex) {
                    emitters.remove(emitter);
                }
            }
        });
    }

    public List<StreamEvent> recentEvents() {
        synchronized (recentEvents) {
            return List.copyOf(recentEvents);
        }
    }

    public int activeSubscribers() {
        return emitters.size();
    }

    @PreDestroy
    void shutdown() {
        sender.shutdownNow();
        log.debug("SSE sender stopped");
    }
}
