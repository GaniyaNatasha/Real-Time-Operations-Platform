CREATE TABLE IF NOT EXISTS devices (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    device_code VARCHAR(64) NOT NULL UNIQUE,
    name VARCHAR(120) NOT NULL,
    location VARCHAR(120) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'UNKNOWN',
    last_seen_at TIMESTAMP(3) NULL,
    last_event_at TIMESTAMP(3) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    INDEX idx_devices_status (status),
    INDEX idx_devices_last_seen (last_seen_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS events (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    device_id BIGINT NOT NULL,
    event_id VARCHAR(100) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    severity VARCHAR(24) NOT NULL DEFAULT 'INFO',
    temperature_c DOUBLE NULL,
    payload_json JSON NOT NULL,
    occurred_at TIMESTAMP(3) NOT NULL,
    received_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    processing_status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    CONSTRAINT uk_events_device_event UNIQUE (device_id, event_id),
    CONSTRAINT fk_events_device FOREIGN KEY (device_id) REFERENCES devices(id),
    INDEX idx_events_occurred (occurred_at),
    INDEX idx_events_type (event_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS rules (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    rule_type VARCHAR(32) NOT NULL,
    threshold_value DOUBLE NULL,
    window_seconds INT NULL,
    target_event_type VARCHAR(64) NULL,
    severity VARCHAR(24) NOT NULL DEFAULT 'WARNING',
    cooldown_seconds INT NOT NULL DEFAULT 300,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS incidents (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    device_id BIGINT NOT NULL,
    rule_id BIGINT NOT NULL,
    dedup_key VARCHAR(180) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'OPEN',
    severity VARCHAR(24) NOT NULL DEFAULT 'WARNING',
    title VARCHAR(200) NOT NULL,
    summary TEXT NOT NULL,
    trigger_event_id BIGINT NULL,
    first_seen_at TIMESTAMP(3) NOT NULL,
    last_seen_at TIMESTAMP(3) NOT NULL,
    acknowledged_at TIMESTAMP(3) NULL,
    resolved_at TIMESTAMP(3) NULL,
    CONSTRAINT fk_incidents_device FOREIGN KEY (device_id) REFERENCES devices(id),
    CONSTRAINT fk_incidents_rule FOREIGN KEY (rule_id) REFERENCES rules(id),
    CONSTRAINT fk_incidents_event FOREIGN KEY (trigger_event_id) REFERENCES events(id),
    INDEX idx_incidents_status (status),
    INDEX idx_incidents_dedup (dedup_key, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS incident_events (
    incident_id BIGINT NOT NULL,
    event_id BIGINT NOT NULL,
    linked_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (incident_id, event_id),
    CONSTRAINT fk_ie_incident FOREIGN KEY (incident_id) REFERENCES incidents(id) ON DELETE CASCADE,
    CONSTRAINT fk_ie_event FOREIGN KEY (event_id) REFERENCES events(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS rule_evaluations (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    rule_id BIGINT NOT NULL,
    device_id BIGINT NOT NULL,
    event_id BIGINT NULL,
    matched BOOLEAN NOT NULL,
    outcome VARCHAR(32) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    evaluated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CONSTRAINT fk_re_rule FOREIGN KEY (rule_id) REFERENCES rules(id),
    CONSTRAINT fk_re_device FOREIGN KEY (device_id) REFERENCES devices(id),
    CONSTRAINT fk_re_event FOREIGN KEY (event_id) REFERENCES events(id),
    INDEX idx_re_device_time (device_id, evaluated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS outbox_tasks (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_type VARCHAR(32) NOT NULL,
    reference_id BIGINT NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_error VARCHAR(1000) NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    INDEX idx_outbox_poll (status, next_retry_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;