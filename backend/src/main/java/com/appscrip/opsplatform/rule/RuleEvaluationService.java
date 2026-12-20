package com.appscrip.opsplatform.rule;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.incident.IncidentLifecycleService;
import com.appscrip.opsplatform.ingestion.EventRecord;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Evaluates the per-event rule types (THRESHOLD, EVENT_TYPE) when an event is ingested.
 * STALE_DEVICE rules have no triggering event and are evaluated by
 * {@link com.appscrip.opsplatform.monitoring.StaleDeviceDetector}.
 *
 * Every evaluation that is actually performed is persisted in rule_evaluations with an
 * outcome and a human-readable reason, so "why was / wasn't an incident created" can be answered.
 * Rules that are not applicable to the event (wrong event type) are skipped without a row,
 * to avoid one audit row per event per rule.
 */
@Service
public class RuleEvaluationService {

    private final RuleRepository ruleRepository;
    private final RuleEvaluationRepository ruleEvaluationRepository;
    private final IncidentLifecycleService incidentLifecycleService;

    public RuleEvaluationService(
        RuleRepository ruleRepository,
        RuleEvaluationRepository ruleEvaluationRepository,
        IncidentLifecycleService incidentLifecycleService
    ) {
        this.ruleRepository = ruleRepository;
        this.ruleEvaluationRepository = ruleEvaluationRepository;
        this.incidentLifecycleService = incidentLifecycleService;
    }

    @Transactional
    public void evaluateForEvent(EventRecord event) {
        Device device = event.getDevice();
        Instant evaluatedAt = event.getOccurredAt() != null ? event.getOccurredAt() : Instant.now();
        List<Rule> enabledRules = ruleRepository.findByEnabledTrue();

        for (Rule rule : enabledRules) {
            Optional<RuleType> type = RuleType.parse(rule.getRuleType());
            if (type.isEmpty()) {
                continue;
            }
            switch (type.get()) {
                case THRESHOLD -> evaluateThreshold(rule, device, event, evaluatedAt);
                case EVENT_TYPE -> evaluateEventType(rule, device, event, evaluatedAt);
                case STALE_DEVICE -> { /* scheduler-driven, not event-driven */ }
            }
        }
    }

    private void evaluateThreshold(Rule rule, Device device, EventRecord event, Instant evaluatedAt) {
        // targetEventType is an optional filter: blank means "any event"
        if (hasTarget(rule) && !matchesTargetEventType(rule, event)) {
            return;
        }

        Double observed = event.getTemperatureC();
        Double threshold = rule.getThresholdValue();
        RuleEvaluation evaluation = newEvaluation(rule, device, event, evaluatedAt);

        if (observed == null || threshold == null) {
            evaluation.setMatched(false);
            evaluation.setOutcome("SKIPPED");
            evaluation.setReason(observed == null
                ? "Event metricValue is null"
                : "Rule thresholdValue is null");
        } else if (observed > threshold) {
            var result = incidentLifecycleService.recordBreach(rule, device, event, observed);
            evaluation.setMatched(true);
            evaluation.setOutcome(result.outcome());
            evaluation.setReason(truncateReason(result.reason()));
        } else {
            evaluation.setMatched(false);
            evaluation.setOutcome("NO_MATCH");
            evaluation.setReason(truncateReason(
                String.format("Observed %.4f not above threshold %.4f", observed, threshold)
            ));
        }
        ruleEvaluationRepository.save(evaluation);
    }

    private void evaluateEventType(Rule rule, Device device, EventRecord event, Instant evaluatedAt) {
        // A misconfigured rule (no target) must never match everything.
        if (!hasTarget(rule) || !matchesTargetEventType(rule, event)) {
            return;
        }
        RuleEvaluation evaluation = newEvaluation(rule, device, event, evaluatedAt);
        var result = incidentLifecycleService.recordEventMatch(rule, device, event);
        evaluation.setMatched(true);
        evaluation.setOutcome(result.outcome());
        evaluation.setReason(truncateReason(result.reason()));
        ruleEvaluationRepository.save(evaluation);
    }

    private RuleEvaluation newEvaluation(Rule rule, Device device, EventRecord event, Instant evaluatedAt) {
        RuleEvaluation evaluation = new RuleEvaluation();
        evaluation.setRule(rule);
        evaluation.setDevice(device);
        evaluation.setEvent(event);
        evaluation.setEvaluatedAt(evaluatedAt);
        return evaluation;
    }

    private boolean hasTarget(Rule rule) {
        return rule.getTargetEventType() != null && !rule.getTargetEventType().isBlank();
    }

    private boolean matchesTargetEventType(Rule rule, EventRecord event) {
        return event.getEventType() != null
            && rule.getTargetEventType().trim().equalsIgnoreCase(event.getEventType().trim());
    }

    private String truncateReason(String reason) {
        if (reason == null) return "";
        return reason.length() <= 500 ? reason : reason.substring(0, 500);
    }
}
