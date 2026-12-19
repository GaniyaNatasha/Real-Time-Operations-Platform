package com.appscrip.opsplatform.incident;

public class IncidentNotFoundException extends RuntimeException {
    public IncidentNotFoundException(Long id) {
        super("Incident not found: " + id);
    }
}
