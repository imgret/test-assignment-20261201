package com.example.homework.notification;

public class NotificationException extends RuntimeException {

    public enum Reason {
        INVALID_INPUT, UNSUPPORTED_TYPE, BLOCKED, RATE_LIMITED, DELIVERY_FAILED, CIRCUIT_OPEN
    }

    private final Reason reason;

    NotificationException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    NotificationException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
