package com.example.homework.notification;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record NotificationRequest(
        @Size(max = 32) String type,
        @NotBlank(message = "Target is mandatory.") @Size(max = 255) String target,
        String payload) {
}
