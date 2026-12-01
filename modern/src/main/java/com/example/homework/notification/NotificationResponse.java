package com.example.homework.notification;

import java.time.Instant;

public record NotificationResponse(
        long id,
        String type,
        String target,
        String payload,
        String status,
        int failureCount,
        long dispatchCount,
        String blocked,
        String message,
        Instant createdAt,
        Instant updatedAt) {
}
