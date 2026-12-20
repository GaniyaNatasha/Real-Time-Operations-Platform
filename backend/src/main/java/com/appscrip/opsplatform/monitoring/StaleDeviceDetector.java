package com.appscrip.opsplatform.monitoring;

import com.appscrip.opsplatform.device.Device;
import com.appscrip.opsplatform.device.DeviceRepository;
import com.appscrip.opsplatform.incident.IncidentLifecycleService;
import com.appscrip.opsplatform.rule.Rule;
import com.appscrip.opsplatform.rule.RuleEvaluation;
import com.appscrip.opsplatform.rule.RuleEvaluationRepository;
import com.appscrip.opsplatform.rule.RuleRepository;
import com.appscrip.opsplatform.rule.RuleType;
import com.appscrip.opsplatform.realtime.LiveIncidentBroadcaster;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Periodically looks for devices that stopped reporting.
 *
 * 1. Marks devices OFFLINE once silent longer than ops.device.offline-after-seconds
 *    (a connectivity view for the dashboard, independent of alerting rules).
 * 2. For every enabled STALE_DEVICE rule, opens an incident for each device silent for
 *    at least the rule's windowSeconds. Dedup / cooldown rules are in IncidentLifecycleService.
 *
 * "Silent" is measured from the server-side lastSeenAt, so device clock skew or replayed
 * old timestamps cannot hide an outage or fake one.
 *
 * Failure isolation: each (rule, device) check runs in its own transaction and exceptions are
 * caught per device, so one bad row cannot stop the sweep. The job is stateless and idempotent:
 * after an application restart the next tick simply re-derives the same state from the database.
 *
 * Limitation: with several application instances every instance would run the sweep. Duplicates
 * are still prevented by the active-incident check, but a distributed lock (e.g. ShedLock)
 * would be the right production choice.
 */
@Component
public class StaleDeviceDetector {

    private static final Logger log = LoggerFactory.getLogger(StaleDeviceDetector.class);

    public record SweepSummary(int devicesChecked, int markedOffline, int incidentsOpened, int errors) {}

    private final DeviceRepository deviceRepository;
    private final RuleRepository ruleRepository;
    private final RuleEvaluationRepository ruleEvaluationRepository;
    private final IncidentLifecycleService incidentLifecycleService;
    private final LiveIncidentBroadcaster broadcaster;
    private final TransactionTemplate tx;
    private final long offlineAfterSeconds;

    public StaleDeviceDetector(
        DeviceRepository deviceRepository,
        RuleRepository ruleRepository,
        RuleEvaluationRepository ruleEvaluationRepository,
        IncidentLifecycleService incidentLifecycleService,
        PlatformTransactionManager transactionManager,
        LiveIncidentBroadcaster broadcaster,
        @Value("${ops.device.offline-after-seconds:120}") long offlineAfterSeconds
    ) {
        this.deviceRepository = deviceRepository;
        this.ruleRepository = ruleRepository;
        this.ruleEvaluationRepository = ruleEvaluationRepository;
        this.incidentLifecycleService = incidentLifecycleService;
        this.broadcaster = broadcaster;
        this.tx = new TransactionTemplate(transactionManager);
        this.offlineAfterSeconds = offlineAfterSeconds;
    }

    @Scheduled(
        fixedDelayString = "${ops.stale-check.interval-ms:30000}",
        initialDelayString = "${ops.stale-check.initial-delay-ms:15000}"
    )
    public void scheduledSweep() {
        try {
            runOnce(Instant.now());
        } catch (RuntimeException ex) {
            // Never let an exception escape: the scheduler would keep running, but we want it logged.
            log.error("STALE_SWEEP_FAILED error={}", ex.toString(), ex);
        }
    }

    /** Public and clock-injectable so tests (and operators via a future endpoint) can drive it. */
    public SweepSummary runOnce(Instant now) {
        int markedOffline = deviceRepository.markOfflineSilentSince(
            now.minus(Duration.ofSeconds(offlineAfterSeconds)), now
        );

        if (markedOffline > 0) {
            broadcaster.publish("DEVICE_STATUS", null, "OFFLINE");
        }

        List<Rule> staleRules = ruleRepository.findByEnabledTrue().stream()
            .filter(r -> RuleType.parse(r.getRuleType()).orElse(null) == RuleType.STALE_DEVICE)
            .filter(r -> r.getWindowSeconds() != null && r.getWindowSeconds() > 0)
            .toList();

        List<Device> devices = deviceRepository.findAll();
        int opened = 0;
        int errors = 0;

        for (Rule rule : staleRules) {
            for (Device candidate : devices) {
                try {
                    Boolean didOpen = tx.execute(status -> checkDevice(rule, candidate.getId(), now));
                    if (Boolean.TRUE.equals(didOpen)) {
                        opened++;
                    }
                } catch (RuntimeException ex) {
                    errors++;
                    log.error("STALE_CHECK_FAILED ruleId={} deviceId={} error={}",
                        rule.getId(), candidate.getId(), ex.toString(), ex);
                }
            }
        }

        SweepSummary summary = new SweepSummary(devices.size(), markedOffline, opened, errors);
        if (markedOffline > 0 || opened > 0 || errors > 0) {
            log.info("STALE_SWEEP devices={} markedOffline={} incidentsOpened={} errors={}",
                summary.devicesChecked(), markedOffline, opened, errors);
        } else {
            log.debug("STALE_SWEEP devices={} nothing to do", summary.devicesChecked());
        }
        return summary;
    }

    private static String truncate(String reason) {
        return reason.length() <= 500 ? reason : reason.substring(0, 500);
    }

    /** @return true if a new incident was opened. Runs inside its own transaction. */
    private boolean checkDevice(Rule rule, Long deviceId, Instant now) {
        // Re-read inside the transaction: the device may have reported since the sweep started.
        Device device = deviceRepository.findById(deviceId).orElse(null);
        if (device == null || device.getLastSeenAt() == null) {
            return false; // never reported: nothing to be "stale" relative to
        }
        long silentSeconds = Duration.between(device.getLastSeenAt(), now).getSeconds();
        if (silentSeconds < rule.getWindowSeconds()) {
            return false;
        }

        var result = incidentLifecycleService.recordStale(rule, device, device.getLastSeenAt(), now);

        // Persist an audit row only when the picture changed: skip ALREADY_ACTIVE entirely, and skip a
        // repeat of the exact same outcome+reason (e.g. COOLDOWN_SUPPRESSED on every sweep tick).
        boolean repeat = ruleEvaluationRepository
            .findFirstByRuleIdAndDeviceIdOrderByEvaluatedAtDescIdDesc(rule.getId(), device.getId())
            .map(last -> last.getOutcome().equals(result.outcome()) && last.getReason().equals(truncate(result.reason())))
            .orElse(false);
        if (!"ALREADY_ACTIVE".equals(result.outcome()) && !repeat) {
            RuleEvaluation evaluation = new RuleEvaluation();
            evaluation.setRule(rule);
            evaluation.setDevice(device);
            evaluation.setMatched(true);
            evaluation.setOutcome(result.outcome());
            evaluation.setReason(truncate(result.reason()));
            evaluation.setEvaluatedAt(now);
            ruleEvaluationRepository.save(evaluation);
        }
        return "INCIDENT_OPENED".equals(result.outcome());
    }
}
