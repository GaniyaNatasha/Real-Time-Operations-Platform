package com.appscrip.opsplatform.incident;

import com.appscrip.opsplatform.ingestion.EventRecord;
import java.time.Instant;

public record LinkedEventResponse(
    Long id,
    String eventId,
    String eventType,
    String severity,
    Double temperatureC,
    String processingStatus,
    Instant occurredAt,
    Instant receivedAt,
    Instant linkedAt
) {
    public static LinkedEventResponse from(IncidentEvent link) {
        EventRecord event = link.getEvent();
        return new LinkedEventResponse(
            event.getId(),
            event.getEventId(),
            event.getEventType(),
            event.getSeverity(),
            event.getTemperatureC(),
            event.getProcessingStatus(),
            event.getOccurredAt(),
            event.getReceivedAt(),
            link.getLinkedAt()
        );
    }
}
