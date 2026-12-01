package com.example.homework.notification;

import java.util.List;

public record NotificationHistoryPage(
        List<NotificationResponse> content, int page, int size, long totalElements, int totalPages) {
}
