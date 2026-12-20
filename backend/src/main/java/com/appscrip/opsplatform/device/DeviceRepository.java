package com.appscrip.opsplatform.device;

import java.util.Optional;
import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface DeviceRepository extends JpaRepository<Device, Long> {
    Optional<Device> findByDeviceCode(String deviceCode);
    boolean existsByDeviceCode(String deviceCode);

    /**
     * Atomic conditional update (not a read-modify-write of the entity) so the
     * scheduler can never overwrite a lastSeenAt/status that ingestion just wrote.
     */
    @Modifying
    @Transactional
    @Query("update Device d set d.status = 'OFFLINE', d.updatedAt = :now "
        + "where d.status <> 'OFFLINE' and d.lastSeenAt is not null and d.lastSeenAt < :cutoff")
    int markOfflineSilentSince(@Param("cutoff") Instant cutoff, @Param("now") Instant now);
}
