package com.appscrip.opsplatform.notification;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

@Service
public class IncidentAlertService {

    private static final Logger log = LoggerFactory.getLogger(IncidentAlertService.class);
    private static final int MAX_RECENT_ALERTS = 100;

    private final Deque<AlertRecord> recentAlerts = new ArrayDeque<>();

    public record AlertRecord(
            Long incidentId,
            String dedupKey,
            String severity,
            String message,
            String requestId,
            Instant dispatchedAt
    ) {}

    public synchronized AlertRecord notifyIncidentOpened(
            Long incidentId,
            String dedupKey,
            String severity,
            String message
    ) {
        String requestId = MDC.get("requestId");
        AlertRecord record = new AlertRecord(
                incidentId,
                dedupKey,
                severity,
                message,
                requestId,
                Instant.now()
        );
        if (recentAlerts.size() >= MAX_RECENT_ALERTS) {
            recentAlerts.removeFirst();
        }
        recentAlerts.addLast(record);
        log.info(
                "ALERT_DISPATCHED incidentId={} dedupKey={} severity={} requestId={} message={}",
                incidentId, dedupKey, severity, requestId, message
        );
        return record;
    }

    public synchronized List<AlertRecord> recentAlerts() {
        return List.copyOf(recentAlerts);
    }
}