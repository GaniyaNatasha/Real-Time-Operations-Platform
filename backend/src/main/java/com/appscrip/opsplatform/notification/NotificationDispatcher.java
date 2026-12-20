package com.appscrip.opsplatform.notification;

import com.appscrip.opsplatform.incident.Incident;
import com.appscrip.opsplatform.incident.IncidentRepository;
import com.appscrip.opsplatform.realtime.LiveIncidentBroadcaster;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Outbox worker: delivers pending notification tasks and retries failures with exponential
 * backoff (retry-base-seconds * 2^(attempt-1), capped at 5 minutes). After max-attempts a task
 * becomes FAILED and stays visible (GET /api/v1/outbox) until an operator requeues it.
 *
 * Guarantees
 *  - Durable: tasks live in MySQL, so a restart or crash loses nothing; the next poll resumes.
 *  - At-least-once: a crash between "sent" and "marked SENT" resends on restart (receivers can
 *    dedupe with the Idempotency-Key header).
 *  - Isolated: a slow or failing external service never blocks event ingestion or incident
 *    creation, because the incident is committed first and notified asynchronously from here.
 *
 * Limitation: designed for one worker instance. To scale out, claim rows with
 * SELECT ... FOR UPDATE SKIP LOCKED.
 */
@Component
public class NotificationDispatcher {

    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);
    private static final long MAX_BACKOFF_SECONDS = 300;

    private final OutboxTaskRepository outboxRepository;
    private final IncidentRepository incidentRepository;
    private final NotificationSender sender;
    private final LiveIncidentBroadcaster broadcaster;
    private final int maxAttempts;
    private final long retryBaseSeconds;

    public NotificationDispatcher(
        OutboxTaskRepository outboxRepository,
        IncidentRepository incidentRepository,
        NotificationSender sender,
        LiveIncidentBroadcaster broadcaster,
        @Value("${ops.notification.max-attempts:8}") int maxAttempts,
        @Value("${ops.notification.retry-base-seconds:5}") long retryBaseSeconds
    ) {
        this.outboxRepository = outboxRepository;
        this.incidentRepository = incidentRepository;
        this.sender = sender;
        this.broadcaster = broadcaster;
        this.maxAttempts = maxAttempts;
        this.retryBaseSeconds = retryBaseSeconds;
    }

    @Scheduled(
        fixedDelayString = "${ops.notification.poll-interval-ms:2000}",
        initialDelayString = "${ops.notification.initial-delay-ms:5000}"
    )
    public void scheduledPoll() {
        try {
            runOnce(Instant.now());
        } catch (RuntimeException ex) {
            log.error("OUTBOX_POLL_FAILED error={}", ex.toString(), ex);
        }
    }

    /** @return number of tasks processed. Public and clock-injectable for tests. */
    public int runOnce(Instant now) {
        List<OutboxTask> due = outboxRepository
            .findTop20ByStatusAndNextRetryAtLessThanEqualOrderByNextRetryAtAsc(OutboxTask.STATUS_PENDING, now);
        for (OutboxTask task : due) {
            process(task, now);
        }
        return due.size();
    }

    private void process(OutboxTask task, Instant now) {
        MDC.put("requestId", "outbox-" + task.getId());
        task.setAttempts(task.getAttempts() + 1);
        try {
            Incident incident = incidentRepository.findById(task.getReferenceId()).orElse(null);
            if (incident == null) {
                task.setStatus(OutboxTask.STATUS_FAILED);
                task.setLastError("Incident " + task.getReferenceId() + " no longer exists");
                log.error("NOTIFICATION_DROPPED taskId={} reason=incident_missing", task.getId());
                return;
            }

            sender.send(incident);

            task.setStatus(OutboxTask.STATUS_SENT);
            task.setLastError(null);
            log.info("NOTIFICATION_SENT taskId={} incidentId={} attempts={} channel={}",
                task.getId(), task.getReferenceId(), task.getAttempts(), sender.channelDescription());
        } catch (Exception ex) {
            String error = ex.toString();
            task.setLastError(error.length() <= 1000 ? error : error.substring(0, 1000));
            if (task.getAttempts() >= maxAttempts) {
                task.setStatus(OutboxTask.STATUS_FAILED);
                log.error("NOTIFICATION_GAVE_UP taskId={} incidentId={} attempts={} error={}",
                    task.getId(), task.getReferenceId(), task.getAttempts(), error);
            } else {
                Duration backoff = backoff(task.getAttempts());
                task.setNextRetryAt(now.plus(backoff));
                log.warn("NOTIFICATION_RETRY_SCHEDULED taskId={} incidentId={} attempt={} nextInSeconds={} error={}",
                    task.getId(), task.getReferenceId(), task.getAttempts(), backoff.getSeconds(), error);
            }
        } finally {
            outboxRepository.save(task);
            broadcaster.publish("NOTIFICATION_" + task.getStatus(), task.getReferenceId(), task.getStatus());
            MDC.remove("requestId");
        }
    }

    Duration backoff(int attempt) {
        long seconds = retryBaseSeconds * (1L << Math.min(Math.max(attempt - 1, 0), 10));
        return Duration.ofSeconds(Math.min(MAX_BACKOFF_SECONDS, seconds));
    }
}
