package com.appscrip.opsplatform.ingestion;

import com.appscrip.opsplatform.rule.RuleEvaluationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs rule evaluation for an event that is ALREADY durably stored.
 *
 * Keeping this separate from storing the event is the key reliability decision: if rule
 * evaluation throws (bug, deadlock, bad rule), the event is still accepted and the device gets a
 * normal response instead of retrying the same poisoned event forever. The event is marked
 * FAILED and {@link EventReprocessor} retries it later.
 */
@Component
public class EventProcessor {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_PROCESSED = "PROCESSED";
    public static final String STATUS_FAILED = "FAILED";

    private static final Logger log = LoggerFactory.getLogger(EventProcessor.class);

    private final EventRepository eventRepository;
    private final RuleEvaluationService ruleEvaluationService;
    private final TransactionTemplate tx;
    private final String faultInjectionDevice;

    public EventProcessor(
        EventRepository eventRepository,
        RuleEvaluationService ruleEvaluationService,
        PlatformTransactionManager transactionManager,
        @Value("${ops.fault.fail-evaluation-for-device:}") String faultInjectionDevice
    ) {
        this.eventRepository = eventRepository;
        this.ruleEvaluationService = ruleEvaluationService;
        this.tx = new TransactionTemplate(transactionManager);
        this.faultInjectionDevice = faultInjectionDevice == null ? "" : faultInjectionDevice.trim();
        if (!this.faultInjectionDevice.isEmpty()) {
            log.warn("FAULT_INJECTION rule evaluation will FAIL for device {}", this.faultInjectionDevice);
        }
    }

    /** Never throws. @return true if evaluation completed and the event is PROCESSED. */
    public boolean processSafely(Long eventDbId) {
        try {
            tx.executeWithoutResult(status -> {
                EventRecord event = eventRepository.findById(eventDbId)
                    .orElseThrow(() -> new IllegalStateException("Event " + eventDbId + " not found"));
                if (!faultInjectionDevice.isEmpty()
                    && faultInjectionDevice.equalsIgnoreCase(event.getDevice().getDeviceCode())) {
                    throw new IllegalStateException("Injected fault for device " + faultInjectionDevice);
                }
                ruleEvaluationService.evaluateForEvent(event);
                event.setProcessingStatus(STATUS_PROCESSED);
                eventRepository.save(event);
            });
            return true;
        } catch (RuntimeException ex) {
            log.error("EVENT_PROCESSING_FAILED eventDbId={} error={}", eventDbId, ex.toString(), ex);
            markFailed(eventDbId);
            return false;
        }
    }

    private void markFailed(Long eventDbId) {
        try {
            tx.executeWithoutResult(status -> eventRepository.findById(eventDbId).ifPresent(event -> {
                event.setProcessingStatus(STATUS_FAILED);
                eventRepository.save(event);
            }));
        } catch (RuntimeException ex) {
            // Event stays PENDING; the reprocessor picks up PENDING events too.
            log.error("EVENT_MARK_FAILED_ERROR eventDbId={} error={}", eventDbId, ex.toString());
        }
    }
}
