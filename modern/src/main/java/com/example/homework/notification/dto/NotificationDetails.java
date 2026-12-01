package com.example.homework.notification.dto;

import com.example.homework.notification.NotificationType;

import java.util.UUID;

public record NotificationDetails(UUID id, NotificationType type, String target, String payload, String hash) {
}
