package com.appscrip.opsplatform.incident;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.ingestion.EventRecord;
import com.appscrip.opsplatform.rule.Rule;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IncidentLifecycleService {

    private static final int DEFAULT_COOLDOWN_SECONDS = 300;
    private static final List<IncidentStatus> ACTIVE_STATUSES =
        List.of(IncidentStatus.OPEN, IncidentStatus.ACKNOWLEDGED);

    private final IncidentRepository incidentRepository;
    private final IncidentEventRepository incidentEventRepository;

    public IncidentLifecycleService(
        IncidentRepository incidentRepository,
        IncidentEventRepository incidentEventRepository
    ) {
        this.incidentRepository = incidentRepository;
        this.incidentEventRepository = incidentEventRepository;
    }

    public record IncidentResult(String outcome, String reason, Incident incident) {}

    @Transactional(readOnly = true)
    public List<IncidentSummaryResponse> listIncidents(IncidentStatus status) {
        List<Incident> incidents = status != null
            ? incidentRepository.findByStatusOrderByLastSeenAtDesc(status)
            : incidentRepository.findAllByOrderByLastSeenAtDesc();
        return incidents.stream().map(IncidentSummaryResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public IncidentDetailResponse getIncident(Long id) {
        Incident incident = incidentRepository.findById(id)
            .orElseThrow(() -> new IncidentNotFoundException(id));
        List<LinkedEventResponse> events = incidentEventRepository
            .findWithEventByIncidentIdOrderByLinkedAtDesc(id)
            .stream()
            .map(LinkedEventResponse::from)
            .toList();
        return IncidentDetailResponse.from(incident, events);
    }

    @Transactional
    public IncidentSummaryResponse acknowledge(Long id) {
        Incident incident = incidentRepository.findById(id)
            .orElseThrow(() -> new IncidentNotFoundException(id));
        if (incident.getStatus() != IncidentStatus.OPEN) {
            throw new InvalidIncidentTransitionException(
                "Incident #" + id + " cannot be acknowledged from status " + incident.getStatus()
            );
        }
        incident.setStatus(IncidentStatus.ACKNOWLEDGED);
        if (incident.getAcknowledgedAt() == null) {
            incident.setAcknowledgedAt(Instant.now());
        }
        return IncidentSummaryResponse.from(incidentRepository.save(incident));
    }

    @Transactional
    public IncidentSummaryResponse resolve(Long id) {
        Incident incident = incidentRepository.findById(id)
            .orElseThrow(() -> new IncidentNotFoundException(id));
        if (incident.getStatus() == IncidentStatus.RESOLVED) {
            throw new InvalidIncidentTransitionException("Incident #" + id + " is already RESOLVED");
        }
        incident.setStatus(IncidentStatus.RESOLVED);
        if (incident.getResolvedAt() == null) {
            incident.setResolvedAt(Instant.now());
        }
        return IncidentSummaryResponse.from(incidentRepository.save(incident));
    }

    @Transactional
    public IncidentResult recordBreach(Rule rule, Device device, EventRecord event, double observedValue) {
        String dedupKey = device.getDeviceCode() + ":" + rule.getId();
        Instant eventTime = event.getOccurredAt() != null ? event.getOccurredAt() : Instant.now();
        int cooldownSeconds = rule.getCooldownSeconds() != null && rule.getCooldownSeconds() >= 0
            ? rule.getCooldownSeconds()
            : DEFAULT_COOLDOWN_SECONDS;

        var activeOpt = incidentRepository.findFirstByDedupKeyAndStatusInOrderByLastSeenAtDesc(
            dedupKey,
            ACTIVE_STATUSES
        );

        if (activeOpt.isPresent()) {
            Incident active = activeOpt.get();
            linkEventIfAbsent(active, event, eventTime);

            Instant cooldownUntil = active.getLastSeenAt().plusSeconds(cooldownSeconds);
            if (eventTime.isBefore(cooldownUntil)) {
                return new IncidentResult(
                    "COOLDOWN_SUPPRESSED",
                    String.format(
                        "Active %s incident #%d within %ds cooldown (lastSeenAt=%s); observed=%.4f",
                        active.getStatus(), active.getId(), cooldownSeconds, active.getLastSeenAt(), observedValue
                    ),
                    active
                );
            }

            active.setLastSeenAt(eventTime);
            active.setSummary(buildSummary(rule, event, observedValue));
            Incident updated = incidentRepository.save(active);
            return new IncidentResult(
                "INCIDENT_UPDATED",
                String.format("Updated %s incident #%d; observed=%.4f", updated.getStatus(), updated.getId(), observedValue),
                updated
            );
        }

        Incident created = new Incident();
        created.setDevice(device);
        created.setRule(rule);
        created.setDedupKey(dedupKey);
        created.setStatus(IncidentStatus.OPEN);
        created.setSeverity(rule.getSeverity() != null && !rule.getSeverity().isBlank() ? rule.getSeverity() : "WARNING");
        created.setTitle(buildTitle(rule, device));
        created.setSummary(buildSummary(rule, event, observedValue));
        created.setTriggerEvent(event);
        created.setFirstSeenAt(eventTime);
        created.setLastSeenAt(eventTime);

        Incident savedIncident = incidentRepository.saveAndFlush(created);
        linkEventIfAbsent(savedIncident, event, eventTime);

        return new IncidentResult(
            "INCIDENT_OPENED",
            String.format("Opened incident #%d for dedupKey=%s; observed=%.4f", savedIncident.getId(), dedupKey, observedValue),
            savedIncident
        );
    }

    private void linkEventIfAbsent(Incident incident, EventRecord event, Instant linkedAt) {
        if (incidentEventRepository.existsByIdIncidentIdAndIdEventId(incident.getId(), event.getId())) {
            return;
        }
        IncidentEvent link = new IncidentEvent();
        link.setId(new IncidentEventId(incident.getId(), event.getId()));
        link.setIncident(incident);
        link.setEvent(event);
        link.setLinkedAt(linkedAt);
        incidentEventRepository.save(link);
    }

    private String buildTitle(Rule rule, Device device) {
        String raw = rule.getName() + " [" + device.getDeviceCode() + "]";
        return raw.length() <= 200 ? raw : raw.substring(0, 200);
    }

    private String buildSummary(Rule rule, EventRecord event, double observedValue) {
        Double threshold = rule.getThresholdValue();
        return String.format(
            "Rule '%s' triggered on event %s (%s): value %.4f breached threshold %.4f",
            rule.getName(),
            event.getEventId(),
            event.getEventType(),
            observedValue,
            threshold != null ? threshold : 0.0
        );
    }
}
