package com.appscrip.opsplatform.api;

import com.appscrip.opsplatform.ingestion.EventProcessor;
import com.appscrip.opsplatform.ingestion.EventRepository;
import com.appscrip.opsplatform.ingestion.IngestionGate;
import com.appscrip.opsplatform.notification.OutboxService;
import com.appscrip.opsplatform.realtime.LiveIncidentBroadcaster;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Operational endpoints: live stream, notification outbox, and decision audit. */
@RestController
@RequestMapping("/api/v1")
public class OpsStatusController {

    private final LiveIncidentBroadcaster broadcaster;
    private final OperationsQueryService queryService;
    private final OutboxService outboxService;
    private final IngestionGate ingestionGate;
    private final EventRepository eventRepository;

    public OpsStatusController(
        LiveIncidentBroadcaster broadcaster,
        OperationsQueryService queryService,
        OutboxService outboxService,
        IngestionGate ingestionGate,
        EventRepository eventRepository
    ) {
        this.broadcaster = broadcaster;
        this.queryService = queryService;
        this.outboxService = outboxService;
        this.ingestionGate = ingestionGate;
        this.eventRepository = eventRepository;
    }

    /**
     * Operational counters in one place: ingestion load / backpressure, event processing health,
     * and live-stream subscribers. Handy for debugging and as a starting point for metrics.
     */
    @GetMapping("/ops/stats")
    public Map<String, Object> stats() {
        Map<String, Object> ingest = new LinkedHashMap<>();
        ingest.put("maxConcurrent", ingestionGate.maxConcurrent());
        ingest.put("inFlight", ingestionGate.inFlight());
        ingest.put("admittedTotal", ingestionGate.admittedTotal());
        ingest.put("rejectedTotal429", ingestionGate.rejectedTotal());

        Map<String, Object> processing = new LinkedHashMap<>();
        processing.put("PENDING", eventRepository.countByProcessingStatus(EventProcessor.STATUS_PENDING));
        processing.put("PROCESSED", eventRepository.countByProcessingStatus(EventProcessor.STATUS_PROCESSED));
        processing.put("FAILED", eventRepository.countByProcessingStatus(EventProcessor.STATUS_FAILED));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ingest", ingest);
        body.put("eventProcessing", processing);
        body.put("streamSubscribers", broadcaster.activeSubscribers());
        return body;
    }

    /** Server-Sent Events. Each message is a "something changed" hint; clients re-fetch via REST. */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        return broadcaster.subscribe();
    }

    @GetMapping("/stream/status")
    public Map<String, Object> streamStatus() {
        return Map.of(
            "subscribers", broadcaster.activeSubscribers(),
            "recent", broadcaster.recentEvents()
        );
    }

    /** Notification queue state: counts per status plus the 50 most recent tasks. */
    @GetMapping("/outbox")
    public Map<String, Object> outbox() {
        return queryService.outbox();
    }

    /** Put a FAILED notification back in the queue. */
    @PostMapping("/outbox/{id}/retry")
    public OperationsQueryService.OutboxTaskView retry(@PathVariable("id") Long id) {
        return OperationsQueryService.toView(outboxService.requeue(id));
    }

    /**
     * Why was (or wasn't) an incident created? Filter by deviceId and/or ruleId.
     * Newest first, default 50, max 500.
     */
    @GetMapping("/rule-evaluations")
    public List<OperationsQueryService.RuleEvaluationView> ruleEvaluations(
        @RequestParam(name = "deviceId", required = false) Long deviceId,
        @RequestParam(name = "ruleId", required = false) Long ruleId,
        @RequestParam(name = "limit", defaultValue = "50") int limit
    ) {
        return queryService.evaluations(deviceId, ruleId, limit);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> notFound(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(Map.of("error", "NOT_FOUND", "message", ex.getMessage()));
    }
}
