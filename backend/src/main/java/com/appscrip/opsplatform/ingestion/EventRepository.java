package com.appscrip.opsplatform.ingestion;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EventRepository extends JpaRepository<EventRecord, Long> {
    Optional<EventRecord> findByDeviceIdAndEventId(Long deviceId, String eventId);
}