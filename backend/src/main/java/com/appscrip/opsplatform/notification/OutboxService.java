package com.appscrip.opsplatform.notification;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OutboxService {

    public static final String INCIDENT_NOTIFICATION = "INCIDENT_NOTIFICATION";

    private final OutboxTaskRepository repository;

    public OutboxService(OutboxTaskRepository repository) {
        this.repository = repository;
    }

    /** Joins the caller's transaction, so the task commits (or rolls back) together with the incident. */
    @Transactional
    public OutboxTask enqueueIncidentNotification(Long incidentId) {
        OutboxTask task = new OutboxTask();
        task.setTaskType(INCIDENT_NOTIFICATION);
        task.setReferenceId(incidentId);
        return repository.save(task);
    }

    /** Operator action: put a FAILED task back in the queue with a fresh attempt budget. */
    @Transactional
    public OutboxTask requeue(Long taskId) {
        OutboxTask task = repository.findById(taskId)
            .orElseThrow(() -> new IllegalArgumentException("Outbox task not found: " + taskId));
        task.setStatus(OutboxTask.STATUS_PENDING);
        task.setAttempts(0);
        task.setLastError(null);
        task.setNextRetryAt(java.time.Instant.now());
        return repository.save(task);
    }
}
