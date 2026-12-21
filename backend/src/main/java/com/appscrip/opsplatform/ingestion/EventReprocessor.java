package com.appscrip.opsplatform.ingestion;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Recovery job for events that were stored but never fully processed:
 *  - FAILED  : rule evaluation threw an exception.
 *  - PENDING : the application crashed or restarted between storing the event and evaluating it.
 *
 * Only events older than min-age are picked up (so we never race the request thread that is
 * still processing them) and younger than max-age (so one permanently broken event does not
 * log errors forever; it stays FAILED and visible in the stats endpoint for investigation).
 * Re-evaluation is safe: incidents are deduplicated by (device, rule) so a repeat cannot create a duplicate incident.
 */
@Component
public class EventReprocessor {

    private static final Logger log = LoggerFactory.getLogger(EventReprocessor.class);

    private final EventRepository eventRepository;
    private final EventProcessor eventProcessor;
    private final long minAgeSeconds;
    private final long maxAgeSeconds;

    public EventReprocessor(
        EventRepository eventRepository,
        EventProcessor eventProcessor,
        @Value("${ops.reprocess.min-age-seconds:30}") long minAgeSeconds,
        @Value("${ops.reprocess.max-age-seconds:3600}") long maxAgeSeconds
    ) {
        this.eventRepository = eventRepository;
        this.eventProcessor = eventProcessor;
        this.minAgeSeconds = minAgeSeconds;
        this.maxAgeSeconds = maxAgeSeconds;
    }

    @Scheduled(
        fixedDelayString = "${ops.reprocess.interval-ms:30000}",
        initialDelayString = "${ops.reprocess.initial-delay-ms:20000}"
    )
    public void scheduledRun() {
        try {
            runOnce(Instant.now());
        } catch (RuntimeException ex) {
            log.error("REPROCESS_RUN_FAILED error={}", ex.toString(), ex);
        }
    }

    /** @return number of events recovered. Public and clock-injectable for tests. */
    public int runOnce(Instant now) {
        List<EventRecord> stuck = eventRepository.findTop50ByProcessingStatusInAndReceivedAtBetweenOrderByIdAsc(
            List.of(EventProcessor.STATUS_FAILED, EventProcessor.STATUS_PENDING),
            now.minus(Duration.ofSeconds(maxAgeSeconds)),
            now.minus(Duration.ofSeconds(minAgeSeconds))
        );
        int recovered = 0;
        for (EventRecord event : stuck) {
            if (eventProcessor.processSafely(event.getId())) {
                recovered++;
            }
        }
        if (!stuck.isEmpty()) {
            log.info("REPROCESS_RUN candidates={} recovered={}", stuck.size(), recovered);
        }
        return recovered;
    }
}
