package com.appscrip.opsplatform.incident;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface IncidentRepository extends JpaRepository<Incident, Long> {
    Optional<Incident> findFirstByDedupKeyAndStatusIn(String dedupKey, Collection<IncidentStatus> statuses);
    Optional<Incident> findFirstByDedupKeyAndStatusInOrderByLastSeenAtDesc(String dedupKey, Collection<IncidentStatus> statuses);
    Optional<Incident> findFirstByDedupKeyAndStatusOrderByLastSeenAtDesc(String dedupKey, IncidentStatus status);
    List<Incident> findByStatusOrderByLastSeenAtDesc(IncidentStatus status);
    List<Incident> findAllByOrderByLastSeenAtDesc();

    @Query("select i from Incident i where i.device.id = :deviceId "
        + "and i.status in :statuses and upper(i.rule.ruleType) = :ruleType")
    List<Incident> findActiveByDeviceAndRuleType(
        @Param("deviceId") Long deviceId,
        @Param("statuses") Collection<IncidentStatus> statuses,
        @Param("ruleType") String ruleType
    );
}
