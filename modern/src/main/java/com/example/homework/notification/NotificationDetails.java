package com.example.homework.notification;

import java.util.UUID;

public record NotificationDetails(UUID id, NotificationType type, String target, String payload, String hash) {
}
