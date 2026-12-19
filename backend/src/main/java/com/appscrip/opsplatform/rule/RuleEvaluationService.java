package com.appscrip.opsplatform.rule;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.incident.IncidentLifecycleService;
import com.appscrip.opsplatform.ingestion.EventRecord;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
            if (!"THRESHOLD".equalsIgnoreCase(rule.getRuleType())) {
                continue;
            }
            if (!matchesTargetEventType(rule, event)) {
                continue;
            }

            Double observed = event.getTemperatureC();
            Double threshold = rule.getThresholdValue();

            RuleEvaluation evaluation = new RuleEvaluation();
            evaluation.setRule(rule);
            evaluation.setDevice(device);
            evaluation.setEvent(event);
            evaluation.setEvaluatedAt(evaluatedAt);

            if (observed == null || threshold == null) {
                evaluation.setMatched(false);
                evaluation.setOutcome("SKIPPED");
                evaluation.setReason(observed == null
                    ? "Event temperatureC is null"
                    : "Rule thresholdValue is null");
                ruleEvaluationRepository.save(evaluation);
                continue;
            }

            if (observed > threshold) {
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
    }

    private boolean matchesTargetEventType(Rule rule, EventRecord event) {
        String target = rule.getTargetEventType();
        if (target == null || target.isBlank()) {
            return true;
        }
        return event.getEventType() != null && target.trim().equalsIgnoreCase(event.getEventType().trim());
    }

    private String truncateReason(String reason) {
        if (reason == null) return "";
        return reason.length() <= 500 ? reason : reason.substring(0, 500);
    }
}
