package com.example.homework.notification;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record NotificationRequest(
        @NotNull(message = "Type is mandatory.") NotificationType type,
        @NotBlank(message = "Target is mandatory.") @Size(max = 255) String target,
        String payload) {
}
