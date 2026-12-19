package com.appscrip.opsplatform.ingestion;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.device.DeviceRepository;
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

    public IngestionService(
        EventRepository eventRepository,
        DeviceRepository deviceRepository,
        ObjectMapper objectMapper,
        RuleEvaluationService ruleEvaluationService
    ) {
        this.eventRepository = eventRepository;
        this.deviceRepository = deviceRepository;
        this.objectMapper = objectMapper;
        this.ruleEvaluationService = ruleEvaluationService;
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

        var existing = eventRepository.findByDeviceIdAndEventId(device.getId(), req.idempotencyKey());
        if (existing.isPresent()) {
            return new IngestResponse(existing.get().getId(), req.idempotencyKey(), true);
        }

        Instant eventTime = req.occurredAt() != null ? req.occurredAt() : Instant.now();
        device.setLastSeenAt(eventTime);
        device.setLastEventAt(eventTime);
        device.setStatus("ONLINE");
        deviceRepository.save(device);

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
        return new IngestResponse(saved.getId(), saved.getEventId(), false);
    }
}