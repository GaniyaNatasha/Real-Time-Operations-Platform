package com.appscrip.opsplatform.rule;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.ingestion.EventRecord;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(
    name = "rule_evaluations",
    indexes = @Index(name = "idx_re_device_time", columnList = "device_id, evaluated_at")
)
public class RuleEvaluation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "rule_id", nullable = false)
    private Rule rule;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "device_id", nullable = false)
    private Device device;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "event_id")
    private EventRecord event;

    @Column(nullable = false)
    private boolean matched;

    @Column(nullable = false, length = 32)
    private String outcome;

    @Column(nullable = false, length = 500)
    private String reason;

    @Column(name = "evaluated_at", nullable = false, updatable = false)
    private Instant evaluatedAt;

    @PrePersist
    void onCreate() {
        if (evaluatedAt == null) evaluatedAt = Instant.now();
    }

    public Long getId() { return id; }
    public Rule getRule() { return rule; }
    public void setRule(Rule rule) { this.rule = rule; }
    public Device getDevice() { return device; }
    public void setDevice(Device device) { this.device = device; }
    public EventRecord getEvent() { return event; }
    public void setEvent(EventRecord event) { this.event = event; }
    public boolean isMatched() { return matched; }
    public void setMatched(boolean matched) { this.matched = matched; }
    public String getOutcome() { return outcome; }
    public void setOutcome(String outcome) { this.outcome = outcome; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public Instant getEvaluatedAt() { return evaluatedAt; }
    public void setEvaluatedAt(Instant evaluatedAt) { this.evaluatedAt = evaluatedAt; }
}
