package com.appscrip.opsplatform.rule;

import java.util.Optional;

/**
 * Supported rule kinds.
 *
 * THRESHOLD     - evaluated per ingested event: metric value above thresholdValue.
 * EVENT_TYPE    - evaluated per ingested event: device reported targetEventType.
 * STALE_DEVICE  - evaluated by a scheduled job: no report from a device for windowSeconds.
 */
public enum RuleType {
    THRESHOLD,
    EVENT_TYPE,
    STALE_DEVICE;

    public static Optional<RuleType> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(RuleType.valueOf(raw.trim().toUpperCase()));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
