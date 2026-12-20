package com.appscrip.opsplatform.realtime;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
public class LiveIncidentBroadcaster {

    private static final long DEFAULT_TIMEOUT_MS = 30L * 60L * 1000L;
    private static final int MAX_RECENT_EVENTS = 50;

    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final Deque<StreamEvent> recentEvents = new ArrayDeque<>();

    public record StreamEvent(
            String eventType,
            Long incidentId,
            String status,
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
                    .data(new StreamEvent("CONNECTED", null, "READY", Instant.now())));
        } catch (IOException ex) {
            cleanup.run();
        }
        return emitter;
    }

    public void publish(String eventType, Long incidentId, String status) {
        StreamEvent payload = new StreamEvent(eventType, incidentId, status, Instant.now());
        synchronized (recentEvents) {
            if (recentEvents.size() >= MAX_RECENT_EVENTS) {
                recentEvents.removeFirst();
            }
            recentEvents.addLast(payload);
        }

        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name("incident")
                        .data(payload));
            } catch (IOException ex) {
                emitters.remove(emitter);
                emitter.completeWithError(ex);
            }
        }
    }

    public List<StreamEvent> recentEvents() {
        synchronized (recentEvents) {
            return List.copyOf(recentEvents);
        }
    }

    public int activeSubscribers() {
        return emitters.size();
    }
}