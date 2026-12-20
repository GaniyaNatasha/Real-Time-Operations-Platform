package com.appscrip.opsplatform.processing;

import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class EventProcessingPolicy {

    private static final Set<String> VALID_STATUSES = Set.of("PENDING", "PROCESSED", "FAILED");

    public boolean canTransition(String currentStatus, String targetStatus) {
        if (targetStatus == null || !VALID_STATUSES.contains(targetStatus)) {
            return false;
        }
        if (currentStatus == null || currentStatus.isBlank() || "PENDING".equals(currentStatus)) {
            return "PROCESSED".equals(targetStatus) || "FAILED".equals(targetStatus);
        }
        if ("FAILED".equals(currentStatus)) {
            return "PROCESSED".equals(targetStatus) || "FAILED".equals(targetStatus);
        }
        return "PROCESSED".equals(targetStatus);
    }

    public boolean isRetryableFailure(Throwable error) {
        if (error == null) {
            return false;
        }
        String name = error.getClass().getName().toLowerCase();
        return name.contains("transient")
                || name.contains("timeout")
                || name.contains("sql")
                || name.contains("jdbc")
                || name.contains("deadlock");
    }
}