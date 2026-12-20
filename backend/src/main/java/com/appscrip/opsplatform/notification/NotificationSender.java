package com.appscrip.opsplatform.notification;

import com.appscrip.opsplatform.incident.Incident;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Delivers one incident notification.
 *
 * Routing ("notify the appropriate operator"): the recipient is chosen from the incident
 * severity via configuration (ops.notification.recipients.*). Replace with a real on-call
 * lookup (rota, device location, escalation policy) in production.
 *
 * Channel: if ops.notification.webhook-url is set, the payload is POSTed there (a stand-in for
 * Slack / PagerDuty / email gateway). Any non-2xx response, timeout or connection error throws,
 * which makes the dispatcher retry. Without a webhook URL the notification is delivered to the
 * built-in alert log only, which cannot fail.
 *
 * Delivery guarantee is AT-LEAST-ONCE. The Idempotency-Key header (incident-{id}) lets the
 * receiving side drop the rare duplicate that happens if we crash between a successful send and
 * marking the task SENT.
 */
@Component
public class NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(NotificationSender.class);

    private final IncidentAlertService alertService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String webhookUrl;
    private final long timeoutMs;
    private final String criticalRecipient;
    private final String warningRecipient;
    private final String infoRecipient;

    public NotificationSender(
        IncidentAlertService alertService,
        ObjectMapper objectMapper,
        @Value("${ops.notification.webhook-url:}") String webhookUrl,
        @Value("${ops.notification.timeout-ms:3000}") long timeoutMs,
        @Value("${ops.notification.recipients.critical:oncall-lead}") String criticalRecipient,
        @Value("${ops.notification.recipients.warning:ops-team}") String warningRecipient,
        @Value("${ops.notification.recipients.info:ops-inbox}") String infoRecipient
    ) {
        this.alertService = alertService;
        this.objectMapper = objectMapper;
        this.webhookUrl = webhookUrl == null ? "" : webhookUrl.trim();
        this.timeoutMs = timeoutMs;
        this.criticalRecipient = criticalRecipient;
        this.warningRecipient = warningRecipient;
        this.infoRecipient = infoRecipient;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(timeoutMs))
            .build();
        log.info("NOTIFICATION_CHANNEL {} timeoutMs={}", channelDescription(), timeoutMs);
    }

    /** Human-readable description of where notifications go; also written to the startup log. */
    public String channelDescription() {
        return webhookConfigured()
            ? "webhook=" + webhookUrl
            : "webhook=NONE (log-only: delivery always succeeds, retries can never happen)";
    }

    public String recipientFor(String severity) {
        if (severity == null) return infoRecipient;
        return switch (severity.toUpperCase()) {
            case "CRITICAL" -> criticalRecipient;
            case "WARNING" -> warningRecipient;
            default -> infoRecipient;
        };
    }

    public boolean webhookConfigured() {
        return !webhookUrl.isEmpty();
    }

    /** @throws Exception when delivery failed and should be retried */
    public void send(Incident incident) throws Exception {
        String recipient = recipientFor(incident.getSeverity());

        if (webhookConfigured()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("incidentId", incident.getId());
            payload.put("title", incident.getTitle());
            payload.put("severity", incident.getSeverity());
            payload.put("status", incident.getStatus().name());
            payload.put("deviceCode", incident.getDevice().getDeviceCode());
            payload.put("ruleName", incident.getRule().getName());
            payload.put("summary", incident.getSummary());
            payload.put("recipient", recipient);
            payload.put("firstSeenAt", String.valueOf(incident.getFirstSeenAt()));

            HttpRequest request = HttpRequest.newBuilder(URI.create(webhookUrl))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "incident-" + incident.getId())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("Webhook returned HTTP " + response.statusCode());
            }
        }

        alertService.notifyIncidentOpened(
            incident.getId(),
            incident.getDedupKey(),
            incident.getSeverity(),
            "to=" + recipient + " " + incident.getTitle()
        );
    }
}
