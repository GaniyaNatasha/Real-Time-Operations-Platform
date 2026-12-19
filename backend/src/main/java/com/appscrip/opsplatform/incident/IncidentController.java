package com.appscrip.opsplatform.incident;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/incidents")
public class IncidentController {

    private final IncidentLifecycleService incidentLifecycleService;

    public IncidentController(IncidentLifecycleService incidentLifecycleService) {
        this.incidentLifecycleService = incidentLifecycleService;
    }

    @GetMapping
    public List<IncidentSummaryResponse> listIncidents(@RequestParam(name = "status", required = false) String status) {
        IncidentStatus parsedStatus = null;
        if (status != null && !status.isBlank()) {
            try {
                parsedStatus = IncidentStatus.valueOf(status.trim().toUpperCase());
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                    "Invalid status '" + status + "'. Expected OPEN, ACKNOWLEDGED, or RESOLVED"
                );
            }
        }
        return incidentLifecycleService.listIncidents(parsedStatus);
    }

    @GetMapping("/{id}")
    public IncidentDetailResponse getIncident(@PathVariable("id") Long id) {
        return incidentLifecycleService.getIncident(id);
    }

    @PostMapping("/{id}/ack")
    public IncidentSummaryResponse acknowledgeIncident(@PathVariable("id") Long id) {
        return incidentLifecycleService.acknowledge(id);
    }

    @PostMapping("/{id}/resolve")
    public IncidentSummaryResponse resolveIncident(@PathVariable("id") Long id) {
        return incidentLifecycleService.resolve(id);
    }

    @ExceptionHandler(IncidentNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(IncidentNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(InvalidIncidentTransitionException.class)
    public ResponseEntity<Map<String, String>> handleInvalidTransition(InvalidIncidentTransitionException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }
}
