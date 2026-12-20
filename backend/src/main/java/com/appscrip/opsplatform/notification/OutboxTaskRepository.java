package com.appscrip.opsplatform.notification;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OutboxTaskRepository extends JpaRepository<OutboxTask, Long> {

    List<OutboxTask> findTop20ByStatusAndNextRetryAtLessThanEqualOrderByNextRetryAtAsc(String status, Instant now);

    List<OutboxTask> findTop50ByOrderByIdDesc();

    long countByStatus(String status);
}
