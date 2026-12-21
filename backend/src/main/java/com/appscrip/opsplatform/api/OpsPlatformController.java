package com.appscrip.opsplatform.api;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.device.DeviceRepository;
import com.appscrip.opsplatform.ingestion.EventRecord;
import com.appscrip.opsplatform.ingestion.EventRepository;
import com.appscrip.opsplatform.ingestion.IngestionGate;
import com.appscrip.opsplatform.ingestion.IngestionService;
import com.appscrip.opsplatform.rule.Rule;
import com.appscrip.opsplatform.rule.RuleType;
import com.appscrip.opsplatform.rule.RuleRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class OpsPlatformController {

    private final DeviceRepository deviceRepository;
    private final RuleRepository ruleRepository;
    private final EventRepository eventRepository;
    private final IngestionService ingestionService;
    private final IngestionGate ingestionGate;

    public OpsPlatformController(
        DeviceRepository deviceRepository,
        RuleRepository ruleRepository,
        EventRepository eventRepository,
        IngestionService ingestionService,
        IngestionGate ingestionGate
    ) {
        this.deviceRepository = deviceRepository;
        this.ruleRepository = ruleRepository;
        this.eventRepository = eventRepository;
        this.ingestionService = ingestionService;
        this.ingestionGate = ingestionGate;
    }

    public static class CreateDeviceRequest {
        @NotBlank public String deviceCode;
        @NotBlank public String name;
        public String location;
        public String zone;
    }

    public static class CreateRuleRequest {
        @NotBlank public String name;
        @NotBlank public String ruleType;
        public Double thresholdValue;
        public Integer windowSeconds;
        public String targetEventType;
        public String severity = "WARNING";
        public Integer cooldownSeconds = 300;
        public boolean enabled = true;
    }

    public static class ToggleRuleRequest {
        @NotNull public Boolean enabled;
    }

    public static class IngestEventRequest {
        @NotBlank public String idempotencyKey;
        @NotBlank public String deviceCode;
        @NotBlank public String metricName;
        // Optional: pure events (e.g. DOOR_OPEN, DEVICE_FAULT) carry no numeric reading.
        public BigDecimal metricValue;
        public Instant occurredAt;
    }

    @PostMapping("/devices")
    public ResponseEntity<Device> createDevice(@Valid @RequestBody CreateDeviceRequest req) {
        if (deviceRepository.existsByDeviceCode(req.deviceCode)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }
        Device d = new Device();
        d.setDeviceCode(req.deviceCode);
        d.setName(req.name);
        String resolvedLocation = (req.location != null && !req.location.isBlank())
            ? req.location
            : (req.zone != null && !req.zone.isBlank() ? req.zone : "DEFAULT");
        d.setLocation(resolvedLocation);
        return ResponseEntity.status(HttpStatus.CREATED).body(deviceRepository.save(d));
    }

    @GetMapping("/devices")
    public List<Device> listDevices() {
        return deviceRepository.findAll();
    }

    @PostMapping("/rules")
    public ResponseEntity<Rule> createRule(@Valid @RequestBody CreateRuleRequest req) {
        RuleType type = RuleType.parse(req.ruleType).orElseThrow(() -> new IllegalArgumentException(
            "Invalid ruleType '" + req.ruleType + "'. Expected THRESHOLD, EVENT_TYPE or STALE_DEVICE"));
        validateRuleShape(type, req);

        Rule r = new Rule();
        r.setName(req.name);
        r.setRuleType(type.name());
        r.setThresholdValue(req.thresholdValue);
        r.setWindowSeconds(req.windowSeconds);
        r.setTargetEventType(req.targetEventType);
        r.setSeverity(req.severity != null && !req.severity.isBlank() ? req.severity : "WARNING");
        r.setCooldownSeconds(req.cooldownSeconds != null ? req.cooldownSeconds : 300);
        r.setEnabled(req.enabled);
        return ResponseEntity.status(HttpStatus.CREATED).body(ruleRepository.save(r));
    }

    private static void validateRuleShape(RuleType type, CreateRuleRequest req) {
        switch (type) {
            case THRESHOLD -> {
                if (req.thresholdValue == null) {
                    throw new IllegalArgumentException("THRESHOLD rule requires thresholdValue");
                }
            }
            case EVENT_TYPE -> {
                if (req.targetEventType == null || req.targetEventType.isBlank()) {
                    throw new IllegalArgumentException("EVENT_TYPE rule requires targetEventType");
                }
            }
            case STALE_DEVICE -> {
                if (req.windowSeconds == null || req.windowSeconds <= 0) {
                    throw new IllegalArgumentException(
                        "STALE_DEVICE rule requires windowSeconds > 0 (max silence before an incident)");
                }
            }
        }
        if (req.cooldownSeconds != null && req.cooldownSeconds < 0) {
            throw new IllegalArgumentException("cooldownSeconds must be >= 0");
        }
    }

    @GetMapping("/rules")
    public List<Rule> listRules() {
        return ruleRepository.findAll();
    }

    @PatchMapping("/rules/{id}/enabled")
    public ResponseEntity<?> toggleRuleEnabled(
        @PathVariable("id") Long id,
        @Valid @RequestBody ToggleRuleRequest req
    ) {
        return ruleRepository.findById(id)
            .<ResponseEntity<?>>map(rule -> {
                rule.setEnabled(req.enabled);
                return ResponseEntity.ok(ruleRepository.save(rule));
            })
            .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("error", "Rule not found: " + id)));
    }

    @GetMapping("/events")
    public List<EventRecord> listEvents(@RequestParam(name = "limit", defaultValue = "200") int limit) {
        // Bounded: the dashboard refreshes often, so never load the whole table.
        // Newest N rows, returned oldest-first so charts and tables keep their natural order.
        int size = Math.max(1, Math.min(limit, 1000));
        List<EventRecord> latest = new ArrayList<>(
            eventRepository.findAll(PageRequest.of(0, size, Sort.by(Sort.Direction.DESC, "id"))).getContent());
        Collections.reverse(latest);
        return latest;
    }

    @PostMapping("/events")
    public ResponseEntity<Map<String, Object>> ingestEvent(@Valid @RequestBody IngestEventRequest req) {
        // Backpressure: when ingestion is at capacity, tell the device to back off and retry
        // later with the SAME idempotencyKey. Nothing is lost; the event stays in its buffer.
        if (!ingestionGate.tryEnter()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "2")
                .body(Map.<String, Object>of(
                    "error", "OVERLOADED",
                    "message", "Ingestion is at capacity. Retry later with the same idempotencyKey.",
                    "retryAfterSeconds", 2
                ));
        }
        IngestionService.IngestResponse res;
        try {
            res = ingestionService.ingest(
                new IngestionService.IngestRequest(
                    req.idempotencyKey,
                    req.deviceCode,
                    req.metricName,
                    req.metricValue,
                    req.occurredAt
                )
            );
        } finally {
            ingestionGate.leave();
        }
        HttpStatus status = res.deduplicated() ? HttpStatus.OK : HttpStatus.CREATED;
        Map<String, Object> body = Map.of(
            "eventId", res.eventId(),
            "idempotencyKey", res.idempotencyKey(),
            "deduplicated", res.deduplicated()
        );
        return ResponseEntity.status(status).body(body);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }
}
