package com.appscrip.opsplatform.incident;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface IncidentEventRepository extends JpaRepository<IncidentEvent, IncidentEventId> {
    List<IncidentEvent> findByIdIncidentIdOrderByLinkedAtDesc(Long incidentId);
    boolean existsByIdIncidentIdAndIdEventId(Long incidentId, Long eventId);

    @Query("select ie from IncidentEvent ie join fetch ie.event where ie.id.incidentId = :incidentId order by ie.linkedAt desc")
    List<IncidentEvent> findWithEventByIncidentIdOrderByLinkedAtDesc(@Param("incidentId") Long incidentId);
}
