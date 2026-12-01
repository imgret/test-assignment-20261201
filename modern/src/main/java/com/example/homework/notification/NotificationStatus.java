package com.example.homework.notification;

public enum NotificationStatus {
    NEW("N"), SENT("S"), FAILED("E"), UNSUPPORTED("U"), REJECTED("R");

    private final String code;

    NotificationStatus(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
