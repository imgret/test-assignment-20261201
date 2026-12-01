package com.example.homework.notification;

import java.time.Instant;
import java.util.UUID;

public record NotificationResponse(
        UUID id,
        NotificationStatus status,
        boolean blocked,
        String message,
        Instant createdAt,
        Instant updatedAt,
        NotificationDetails notification) {
}
