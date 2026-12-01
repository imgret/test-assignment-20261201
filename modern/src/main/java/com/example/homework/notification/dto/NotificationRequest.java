package com.example.homework.notification.dto;

import com.example.homework.notification.NotificationType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record NotificationRequest(
        @NotNull(message = "Type is mandatory.") NotificationType type,
        @NotBlank(message = "Target is mandatory.") @Size(max = 255) String target,
        @NotNull(message = "Payload is mandatory.") String payload
) {}
