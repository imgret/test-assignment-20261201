package com.example.homework.notification.dto;

import java.util.List;

public record NotificationHistoryPage(
        List<NotificationResponse> content, int page, int size, long totalElements, int totalPages
) {}
