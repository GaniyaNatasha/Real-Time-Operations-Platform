package com.appscrip.opsplatform.ingestion;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.device.DeviceRepository;
import com.appscrip.opsplatform.incident.IncidentLifecycleService;
import com.appscrip.opsplatform.realtime.LiveIncidentBroadcaster;
import com.appscrip.opsplatform.rule.RuleEvaluationService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IngestionService {

    private final EventRepository eventRepository;
    private final DeviceRepository deviceRepository;
    private final ObjectMapper objectMapper;
    private final RuleEvaluationService ruleEvaluationService;
    private final IncidentLifecycleService incidentLifecycleService;
    private final LiveIncidentBroadcaster broadcaster;

    public IngestionService(
        EventRepository eventRepository,
        DeviceRepository deviceRepository,
        ObjectMapper objectMapper,
        RuleEvaluationService ruleEvaluationService,
        IncidentLifecycleService incidentLifecycleService,
        LiveIncidentBroadcaster broadcaster
    ) {
        this.eventRepository = eventRepository;
        this.deviceRepository = deviceRepository;
        this.objectMapper = objectMapper;
        this.ruleEvaluationService = ruleEvaluationService;
        this.incidentLifecycleService = incidentLifecycleService;
        this.broadcaster = broadcaster;
    }

    public record IngestRequest(
        String idempotencyKey,
        String deviceCode,
        String metricName,
        BigDecimal metricValue,
        Instant occurredAt
    ) {}

    public record IngestResponse(Long eventId, String idempotencyKey, boolean deduplicated) {}

    @Transactional
    public IngestResponse ingest(IngestRequest req) {
        Device device = deviceRepository.findByDeviceCode(req.deviceCode())
            .orElseThrow(() -> new IllegalArgumentException("Unknown deviceCode: " + req.deviceCode()));

        Instant receivedAt = Instant.now();

        var existing = eventRepository.findByDeviceIdAndEventId(device.getId(), req.idempotencyKey());
        if (existing.isPresent()) {
            // A replayed duplicate still proves the device is alive and reachable.
            markDeviceSeen(device, receivedAt, null);
            return new IngestResponse(existing.get().getId(), req.idempotencyKey(), true);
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

        EventRecord saved;
        try {
            saved = eventRepository.saveAndFlush(record);
        } catch (DataIntegrityViolationException race) {
            EventRecord winner = eventRepository.findByDeviceIdAndEventId(device.getId(), req.idempotencyKey())
                .orElseThrow(() -> race);
            return new IngestResponse(winner.getId(), winner.getEventId(), true);
        }

        ruleEvaluationService.evaluateForEvent(saved);
        saved.setProcessingStatus("PROCESSED");
        eventRepository.save(saved);
        broadcaster.publishAfterCommit("EVENT_INGESTED", null, null, device.getDeviceCode(), saved.getId());
        return new IngestResponse(saved.getId(), saved.getEventId(), false);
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
