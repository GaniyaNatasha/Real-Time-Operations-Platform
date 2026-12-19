package com.appscrip.opsplatform.incident;

import java.time.Instant;
import java.util.List;

public record IncidentDetailResponse(
    Long id,
    Long deviceId,
    String deviceCode,
    String deviceName,
    Long ruleId,
    String ruleName,
    String dedupKey,
    IncidentStatus status,
    String severity,
    String title,
    String summary,
    Long triggerEventId,
    Instant firstSeenAt,
    Instant lastSeenAt,
    Instant acknowledgedAt,
    Instant resolvedAt,
    List<LinkedEventResponse> events
) {
    public static IncidentDetailResponse from(Incident incident, List<LinkedEventResponse> events) {
        return new IncidentDetailResponse(
            incident.getId(),
            incident.getDevice().getId(),
            incident.getDevice().getDeviceCode(),
            incident.getDevice().getName(),
            incident.getRule().getId(),
            incident.getRule().getName(),
            incident.getDedupKey(),
            incident.getStatus(),
            incident.getSeverity(),
            incident.getTitle(),
            incident.getSummary(),
            incident.getTriggerEvent() != null ? incident.getTriggerEvent().getId() : null,
            incident.getFirstSeenAt(),
            incident.getLastSeenAt(),
            incident.getAcknowledgedAt(),
            incident.getResolvedAt(),
            events
        );
    }
}
