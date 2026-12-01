package com.example.homework.notification;

import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum NotificationType {
    EMAIL, SMS, PUSH;

    @JsonCreator
    public static NotificationType fromJson(String value) {
        return value == null ? null : valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
