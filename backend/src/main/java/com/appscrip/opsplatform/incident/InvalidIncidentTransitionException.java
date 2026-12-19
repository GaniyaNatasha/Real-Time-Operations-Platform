package com.appscrip.opsplatform.incident;

public class InvalidIncidentTransitionException extends RuntimeException {
    public InvalidIncidentTransitionException(String message) {
        super(message);
    }
}
