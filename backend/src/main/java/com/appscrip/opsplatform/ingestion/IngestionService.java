package com.appscrip.opsplatform.ingestion;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.device.DeviceRepository;
import com.appscrip.opsplatform.incident.IncidentLifecycleService;
import com.appscrip.opsplatform.realtime.LiveIncidentBroadcaster;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Two-phase ingestion:
 *
 *  1. STORE (one short transaction): validate the device, drop duplicates, update the device's
 *     liveness, persist the event as PENDING. Once this commits the event is durable and the
 *     device can be told "accepted".
 *  2. EVALUATE (separate transaction, see {@link EventProcessor}): run rules. If this fails the
 *     event is marked FAILED and recovered later by {@link EventReprocessor}; the device is not
 *     punished for a platform-side problem.
 *
 * Delivery model: at-least-once from the device, made effectively-once by the idempotency key
 * (unique per device) so replays, retries and duplicate deliveries change nothing.
 */
@Service
public class IngestionService {

    private final EventRepository eventRepository;
    private final DeviceRepository deviceRepository;
    private final ObjectMapper objectMapper;
    private final IncidentLifecycleService incidentLifecycleService;
    private final LiveIncidentBroadcaster broadcaster;
    private final EventProcessor eventProcessor;
    private final TransactionTemplate tx;

    public IngestionService(
        EventRepository eventRepository,
        DeviceRepository deviceRepository,
        ObjectMapper objectMapper,
        IncidentLifecycleService incidentLifecycleService,
        LiveIncidentBroadcaster broadcaster,
        EventProcessor eventProcessor,
        PlatformTransactionManager transactionManager
    ) {
        this.eventRepository = eventRepository;
        this.deviceRepository = deviceRepository;
        this.objectMapper = objectMapper;
        this.incidentLifecycleService = incidentLifecycleService;
        this.broadcaster = broadcaster;
        this.eventProcessor = eventProcessor;
        this.tx = new TransactionTemplate(transactionManager);
    }

    public record IngestRequest(
        String idempotencyKey,
        String deviceCode,
        String metricName,
        BigDecimal metricValue,
        Instant occurredAt
    ) {}

    public record IngestResponse(Long eventId, String idempotencyKey, boolean deduplicated) {}

    private record StoreResult(IngestResponse response, boolean created) {}

    public IngestResponse ingest(IngestRequest req) {
        StoreResult stored;
        try {
            stored = tx.execute(status -> store(req));
        } catch (DataIntegrityViolationException race) {
            // Two deliveries of the same key raced and the other one committed first.
            // The failed transaction is rolled back, so read the winner in a fresh one.
            stored = tx.execute(status -> existingAsDuplicate(req));
        }

        if (stored.created()) {
            eventProcessor.processSafely(stored.response().eventId());
        }
        return stored.response();
    }

    private StoreResult store(IngestRequest req) {
        Device device = deviceRepository.findByDeviceCode(req.deviceCode())
            .orElseThrow(() -> new IllegalArgumentException("Unknown deviceCode: " + req.deviceCode()));

        Instant receivedAt = Instant.now();

        var existing = eventRepository.findByDeviceIdAndEventId(device.getId(), req.idempotencyKey());
        if (existing.isPresent()) {
            // A replayed duplicate still proves the device is alive and reachable.
            markDeviceSeen(device, receivedAt, null);
            return new StoreResult(new IngestResponse(existing.get().getId(), req.idempotencyKey(), true), false);
        }

        Instant eventTime = req.occurredAt() != null ? req.occurredAt() : receivedAt;
        markDeviceSeen(device, receivedAt, eventTime);

        EventRecord record = new EventRecord();
        record.setDevice(device);
        record.setEventId(req.idempotencyKey());
        record.setEventType(req.metricName());
        record.setTemperatureC(req.metricValue() != null ? req.metricValue().doubleValue() : null);
        try {
            record.setPayloadJson(objectMapper.writeValueAsString(req));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to serialize event payload", e);
        }
        record.setOccurredAt(eventTime);
        record.setProcessingStatus(EventProcessor.STATUS_PENDING);

        EventRecord saved = eventRepository.saveAndFlush(record);
        broadcaster.publishAfterCommit("EVENT_INGESTED", null, null, device.getDeviceCode(), saved.getId());
        return new StoreResult(new IngestResponse(saved.getId(), saved.getEventId(), false), true);
    }

    private StoreResult existingAsDuplicate(IngestRequest req) {
        Device device = deviceRepository.findByDeviceCode(req.deviceCode())
            .orElseThrow(() -> new IllegalArgumentException("Unknown deviceCode: " + req.deviceCode()));
        EventRecord winner = eventRepository.findByDeviceIdAndEventId(device.getId(), req.idempotencyKey())
            .orElseThrow(() -> new IllegalStateException(
                "Duplicate key conflict but no stored event for " + req.idempotencyKey()));
        return new StoreResult(new IngestResponse(winner.getId(), winner.getEventId(), true), false);
    }

    /**
     * lastSeenAt is SERVER receive time (monotonic, cannot be skewed or backfilled by the
     * device) and drives offline detection. lastEventAt is the device-reported event time and
     * only ever moves forward, so replaying old buffered events after a reconnect cannot
     * rewind it. Any report from the device also closes open "device stopped reporting"
     * incidents.
     */
    private void markDeviceSeen(Device device, Instant receivedAt, Instant eventTime) {
        if (device.getLastSeenAt() == null || receivedAt.isAfter(device.getLastSeenAt())) {
            device.setLastSeenAt(receivedAt);
        }
        if (eventTime != null
            && (device.getLastEventAt() == null || eventTime.isAfter(device.getLastEventAt()))) {
            device.setLastEventAt(eventTime);
        }
        device.setStatus("ONLINE");
        deviceRepository.save(device);
        incidentLifecycleService.autoResolveStaleIncidents(device, receivedAt);
    }
}
