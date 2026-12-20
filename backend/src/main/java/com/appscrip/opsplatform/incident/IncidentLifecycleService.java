package com.appscrip.opsplatform.incident;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.ingestion.EventRecord;
import com.appscrip.opsplatform.notification.OutboxService;
import com.appscrip.opsplatform.realtime.LiveIncidentBroadcaster;
import com.appscrip.opsplatform.rule.Rule;
import com.appscrip.opsplatform.rule.RuleType;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IncidentLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(IncidentLifecycleService.class);
    private static final int DEFAULT_COOLDOWN_SECONDS = 300;
    private static final List<IncidentStatus> ACTIVE_STATUSES =
        List.of(IncidentStatus.OPEN, IncidentStatus.ACKNOWLEDGED);

    private final IncidentRepository incidentRepository;
    private final IncidentEventRepository incidentEventRepository;
    private final OutboxService outboxService;
    private final LiveIncidentBroadcaster broadcaster;

    public IncidentLifecycleService(
        IncidentRepository incidentRepository,
        IncidentEventRepository incidentEventRepository,
        OutboxService outboxService,
        LiveIncidentBroadcaster broadcaster
    ) {
        this.incidentRepository = incidentRepository;
        this.incidentEventRepository = incidentEventRepository;
        this.outboxService = outboxService;
        this.broadcaster = broadcaster;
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
        Incident saved = incidentRepository.save(incident);
        broadcaster.publishAfterCommit("INCIDENT_ACKNOWLEDGED", saved.getId(), saved.getStatus().name());
        return IncidentSummaryResponse.from(saved);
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
        Incident saved = incidentRepository.save(incident);
        broadcaster.publishAfterCommit("INCIDENT_RESOLVED", saved.getId(), saved.getStatus().name());
        return IncidentSummaryResponse.from(saved);
    }

    // ------------------------------------------------------------------
    // Rule matches driven by an ingested event
    // ------------------------------------------------------------------

    /** THRESHOLD rule: metric value above the rule's threshold. */
    @Transactional
    public IncidentResult recordBreach(Rule rule, Device device, EventRecord event, double observedValue) {
        return openOrUpdate(
            rule, device, event,
            buildSummary(rule, event, observedValue),
            String.format("observed=%.4f", observedValue)
        );
    }

    /** EVENT_TYPE rule: the device reported the event type the rule is watching for. */
    @Transactional
    public IncidentResult recordEventMatch(Rule rule, Device device, EventRecord event) {
        String summary = String.format(
            "Rule '%s' triggered: device %s reported event type %s (event %s)",
            rule.getName(), device.getDeviceCode(), event.getEventType(), event.getEventId()
        );
        return openOrUpdate(rule, device, event, summary, "eventType=" + event.getEventType());
    }

    private IncidentResult openOrUpdate(
        Rule rule, Device device, EventRecord event, String summary, String detail
    ) {
        String dedupKey = dedupKey(rule, device);
        Instant eventTime = event.getOccurredAt() != null ? event.getOccurredAt() : Instant.now();
        int cooldownSeconds = cooldownSeconds(rule);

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
                        "Active %s incident #%d within %ds cooldown (lastSeenAt=%s); %s",
                        active.getStatus(), active.getId(), cooldownSeconds, active.getLastSeenAt(), detail
                    ),
                    active
                );
            }

            active.setLastSeenAt(eventTime);
            active.setSummary(summary);
            Incident updated = incidentRepository.save(active);
            broadcaster.publishAfterCommit("INCIDENT_UPDATED", updated.getId(), updated.getStatus().name());
            return new IncidentResult(
                "INCIDENT_UPDATED",
                String.format("Updated %s incident #%d; %s", updated.getStatus(), updated.getId(), detail),
                updated
            );
        }

        Incident created = newIncident(rule, device, dedupKey, summary, eventTime);
        created.setTriggerEvent(event);
        Incident savedIncident = incidentRepository.saveAndFlush(created);
        linkEventIfAbsent(savedIncident, event, eventTime);
        onIncidentOpened(savedIncident);

        return new IncidentResult(
            "INCIDENT_OPENED",
            String.format("Opened incident #%d for dedupKey=%s; %s", savedIncident.getId(), dedupKey, detail),
            savedIncident
        );
    }

    // ------------------------------------------------------------------
    // STALE_DEVICE: driven by the scheduler, there is no triggering event
    // ------------------------------------------------------------------

    /**
     * Opens an incident because the device has been silent for longer than the rule allows.
     * Outcomes: INCIDENT_OPENED, ALREADY_ACTIVE (an open/acknowledged incident exists),
     * COOLDOWN_SUPPRESSED (an operator just resolved one and the device is still silent).
     */
    @Transactional
    public IncidentResult recordStale(Rule rule, Device device, Instant lastSeenAt, Instant now) {
        String dedupKey = dedupKey(rule, device);
        long silentSeconds = Duration.between(lastSeenAt, now).getSeconds();

        var activeOpt = incidentRepository.findFirstByDedupKeyAndStatusInOrderByLastSeenAtDesc(
            dedupKey,
            ACTIVE_STATUSES
        );
        if (activeOpt.isPresent()) {
            Incident active = activeOpt.get();
            return new IncidentResult(
                "ALREADY_ACTIVE",
                String.format("Active %s incident #%d exists; device silent for %ds", active.getStatus(), active.getId(), silentSeconds),
                active
            );
        }

        // An operator resolved a stale incident but the device still has not reported:
        // do not re-open it until the cooldown has elapsed. If the device reported since
        // the resolution, it is a genuinely new outage and we alert immediately.
        var lastResolved = incidentRepository.findFirstByDedupKeyAndStatusOrderByLastSeenAtDesc(
            dedupKey,
            IncidentStatus.RESOLVED
        );
        if (lastResolved.isPresent() && lastResolved.get().getResolvedAt() != null) {
            Instant resolvedAt = lastResolved.get().getResolvedAt();
            // >= (not >): an auto-resolve on reconnect stamps resolvedAt with the very same
            // instant as the device's lastSeenAt, and that must count as 'reported since'.
            // A manual resolve happens while the device is silent, so lastSeenAt < resolvedAt.
            boolean reportedSinceResolved = !lastSeenAt.isBefore(resolvedAt);
            if (!reportedSinceResolved && now.isBefore(resolvedAt.plusSeconds(cooldownSeconds(rule)))) {
                return new IncidentResult(
                    "COOLDOWN_SUPPRESSED",
                    String.format(
                        "Incident #%d was resolved at %s, device has not reported since; cooldown %ds",
                        lastResolved.get().getId(), resolvedAt, cooldownSeconds(rule)
                    ),
                    lastResolved.get()
                );
            }
        }

        String summary = String.format(
            "Rule '%s' triggered: device %s has not reported for %ds (limit %ds); last seen at %s",
            rule.getName(), device.getDeviceCode(), silentSeconds, rule.getWindowSeconds(), lastSeenAt
        );
        Incident created = newIncident(rule, device, dedupKey, summary, now);
        Incident saved = incidentRepository.saveAndFlush(created);
        onIncidentOpened(saved);
        return new IncidentResult(
            "INCIDENT_OPENED",
            String.format("Opened incident #%d for dedupKey=%s; silent=%ds limit=%ds", saved.getId(), dedupKey, silentSeconds, rule.getWindowSeconds()),
            saved
        );
    }

    /**
     * Called when a device reports again. Any open/acknowledged "device stopped reporting"
     * incident is closed automatically, so the next outage can raise a fresh incident
     * instead of being swallowed by a stale one that nobody resolved.
     *
     * @return number of incidents auto-resolved
     */
    @Transactional
    public int autoResolveStaleIncidents(Device device, Instant now) {
        List<Incident> stale = incidentRepository.findActiveByDeviceAndRuleType(
            device.getId(), ACTIVE_STATUSES, RuleType.STALE_DEVICE.name()
        );
        for (Incident incident : stale) {
            incident.setStatus(IncidentStatus.RESOLVED);
            incident.setResolvedAt(now);
            incident.setSummary(incident.getSummary() + " | Auto-resolved: device resumed reporting at " + now);
            incidentRepository.save(incident);
            broadcaster.publishAfterCommit("INCIDENT_RESOLVED", incident.getId(), "RESOLVED");
            log.info("INCIDENT_AUTO_RESOLVED incidentId={} deviceCode={} reason=device_reconnected",
                incident.getId(), device.getDeviceCode());
        }
        return stale.size();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /**
     * Runs inside the transaction that creates the incident. The outbox row therefore commits
     * atomically with the incident: a crash right after commit can never lose the notification.
     */
    private void onIncidentOpened(Incident incident) {
        outboxService.enqueueIncidentNotification(incident.getId());
        broadcaster.publishAfterCommit("INCIDENT_OPENED", incident.getId(), incident.getStatus().name());
    }

    private Incident newIncident(Rule rule, Device device, String dedupKey, String summary, Instant at) {
        Incident created = new Incident();
        created.setDevice(device);
        created.setRule(rule);
        created.setDedupKey(dedupKey);
        created.setStatus(IncidentStatus.OPEN);
        created.setSeverity(rule.getSeverity() != null && !rule.getSeverity().isBlank() ? rule.getSeverity() : "WARNING");
        created.setTitle(buildTitle(rule, device));
        created.setSummary(summary);
        created.setFirstSeenAt(at);
        created.setLastSeenAt(at);
        return created;
    }

    private String dedupKey(Rule rule, Device device) {
        return device.getDeviceCode() + ":" + rule.getId();
    }

    private int cooldownSeconds(Rule rule) {
        return rule.getCooldownSeconds() != null && rule.getCooldownSeconds() >= 0
            ? rule.getCooldownSeconds()
            : DEFAULT_COOLDOWN_SECONDS;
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
