package com.example.homework.notification.dto;

import com.example.homework.notification.NotificationStatus;

import java.time.Instant;
import java.util.UUID;

public record NotificationResponse(
        UUID id,
        NotificationStatus status,
        boolean blocked,
        String message,
        Instant createdAt,
        Instant updatedAt,
        NotificationDetails notification
) {}
