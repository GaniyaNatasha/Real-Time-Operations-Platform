package com.appscrip.opsplatform.ingestion;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EventRepository extends JpaRepository<EventRecord, Long> {
    Optional<EventRecord> findByDeviceIdAndEventId(Long deviceId, String eventId);

    /** Events whose rule evaluation never completed (failed, or the process died after storing them). */
    List<EventRecord> findTop50ByProcessingStatusInAndReceivedAtBetweenOrderByIdAsc(
        Collection<String> statuses, Instant from, Instant to);

    long countByProcessingStatus(String processingStatus);
}
