package com.appscrip.opsplatform.incident;

import com.appscrip.opsplatform.ingestion.EventRecord;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "incident_events")
public class IncidentEvent {

    @EmbeddedId
    private IncidentEventId id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @MapsId("incidentId")
    @JoinColumn(name = "incident_id", nullable = false)
    private Incident incident;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @MapsId("eventId")
    @JoinColumn(name = "event_id", nullable = false)
    private EventRecord event;

    @Column(name = "linked_at", nullable = false, updatable = false)
    private Instant linkedAt;

    @PrePersist
    void onCreate() {
        if (linkedAt == null) linkedAt = Instant.now();
        if (id == null && incident != null && event != null) {
            id = new IncidentEventId(incident.getId(), event.getId());
        }
    }

    public IncidentEventId getId() { return id; }
    public void setId(IncidentEventId id) { this.id = id; }
    public Incident getIncident() { return incident; }
    public void setIncident(Incident incident) { this.incident = incident; }
    public EventRecord getEvent() { return event; }
    public void setEvent(EventRecord event) { this.event = event; }
    public Instant getLinkedAt() { return linkedAt; }
    public void setLinkedAt(Instant linkedAt) { this.linkedAt = linkedAt; }
}
