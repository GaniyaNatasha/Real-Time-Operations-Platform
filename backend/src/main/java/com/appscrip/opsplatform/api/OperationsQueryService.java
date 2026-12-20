package com.appscrip.opsplatform.api;

import com.appscrip.opsplatform.notification.OutboxTask;
import com.appscrip.opsplatform.notification.OutboxTaskRepository;
import com.appscrip.opsplatform.rule.RuleEvaluation;
import com.appscrip.opsplatform.rule.RuleEvaluationRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read-only views used to investigate what the platform did and why. */
@Service
public class OperationsQueryService {

    public record RuleEvaluationView(
        Long id,
        Long ruleId,
        String ruleName,
        String ruleType,
        Long deviceId,
        String deviceCode,
        Long eventDbId,
        String eventKey,
        boolean matched,
        String outcome,
        String reason,
        Instant evaluatedAt
    ) {}

    public record OutboxTaskView(
        Long id,
        String taskType,
        Long incidentId,
        String status,
        int attempts,
        Instant nextRetryAt,
        String lastError,
        Instant createdAt
    ) {}

    private final RuleEvaluationRepository evaluationRepository;
    private final OutboxTaskRepository outboxRepository;

    public OperationsQueryService(
        RuleEvaluationRepository evaluationRepository,
        OutboxTaskRepository outboxRepository
    ) {
        this.evaluationRepository = evaluationRepository;
        this.outboxRepository = outboxRepository;
    }

    /**
     * Answers "why was / wasn't an incident created": every evaluation that was performed, with
     * the outcome (INCIDENT_OPENED, COOLDOWN_SUPPRESSED, NO_MATCH, SKIPPED...) and a reason.
     */
    @Transactional(readOnly = true)
    public List<RuleEvaluationView> evaluations(Long deviceId, Long ruleId, int limit) {
        Pageable page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)),
            Sort.by(Sort.Direction.DESC, "evaluatedAt", "id"));

        List<RuleEvaluation> rows;
        if (deviceId != null && ruleId != null) {
            rows = evaluationRepository.findByDeviceIdAndRuleId(deviceId, ruleId, page);
        } else if (deviceId != null) {
            rows = evaluationRepository.findByDeviceId(deviceId, page);
        } else if (ruleId != null) {
            rows = evaluationRepository.findByRuleId(ruleId, page);
        } else {
            rows = evaluationRepository.findAll(page).getContent();
        }

        return rows.stream().map(e -> new RuleEvaluationView(
            e.getId(),
            e.getRule().getId(),
            e.getRule().getName(),
            e.getRule().getRuleType(),
            e.getDevice().getId(),
            e.getDevice().getDeviceCode(),
            e.getEvent() != null ? e.getEvent().getId() : null,
            e.getEvent() != null ? e.getEvent().getEventId() : null,
            e.isMatched(),
            e.getOutcome(),
            e.getReason(),
            e.getEvaluatedAt()
        )).toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> outbox() {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put(OutboxTask.STATUS_PENDING, outboxRepository.countByStatus(OutboxTask.STATUS_PENDING));
        counts.put(OutboxTask.STATUS_SENT, outboxRepository.countByStatus(OutboxTask.STATUS_SENT));
        counts.put(OutboxTask.STATUS_FAILED, outboxRepository.countByStatus(OutboxTask.STATUS_FAILED));

        List<OutboxTaskView> tasks = outboxRepository.findTop50ByOrderByIdDesc().stream()
            .map(OperationsQueryService::toView)
            .toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("counts", counts);
        body.put("tasks", tasks);
        return body;
    }

    public static OutboxTaskView toView(OutboxTask t) {
        return new OutboxTaskView(
            t.getId(), t.getTaskType(), t.getReferenceId(), t.getStatus(),
            t.getAttempts(), t.getNextRetryAt(), t.getLastError(), t.getCreatedAt()
        );
    }
}
