package com.appscrip.opsplatform.incident;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IncidentRepository extends JpaRepository<Incident, Long> {
    Optional<Incident> findFirstByDedupKeyAndStatusIn(String dedupKey, Collection<IncidentStatus> statuses);
    Optional<Incident> findFirstByDedupKeyAndStatusInOrderByLastSeenAtDesc(String dedupKey, Collection<IncidentStatus> statuses);
    Optional<Incident> findFirstByDedupKeyAndStatusOrderByLastSeenAtDesc(String dedupKey, IncidentStatus status);
    List<Incident> findByStatusOrderByLastSeenAtDesc(IncidentStatus status);
    List<Incident> findAllByOrderByLastSeenAtDesc();
}
