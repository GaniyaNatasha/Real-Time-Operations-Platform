package com.appscrip.opsplatform.incident;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.io.Serializable;
import java.util.Objects;

@Embeddable
public class IncidentEventId implements Serializable {

    @Column(name = "incident_id", nullable = false)
    private Long incidentId;

    @Column(name = "event_id", nullable = false)
    private Long eventId;

    public IncidentEventId() {}

    public IncidentEventId(Long incidentId, Long eventId) {
        this.incidentId = incidentId;
        this.eventId = eventId;
    }

    public Long getIncidentId() { return incidentId; }
    public void setIncidentId(Long incidentId) { this.incidentId = incidentId; }
    public Long getEventId() { return eventId; }
    public void setEventId(Long eventId) { this.eventId = eventId; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof IncidentEventId that)) return false;
        return Objects.equals(incidentId, that.incidentId) && Objects.equals(eventId, that.eventId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(incidentId, eventId);
    }
}
