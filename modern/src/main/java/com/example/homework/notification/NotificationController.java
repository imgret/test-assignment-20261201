package com.example.homework.notification;

import com.example.homework.notification.dto.NotificationHistoryPage;
import com.example.homework.notification.dto.NotificationRequest;
import com.example.homework.notification.dto.NotificationResponse;
import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/legacy/notifications")
public class NotificationController {

    private final NotificationService service;

    public NotificationController(NotificationService service) {
        this.service = service;
    }

    @PostMapping("/send")
    public NotificationResponse send(@Valid @RequestBody NotificationRequest request) {
        return service.processNotification(request.type(), request.target(), request.payload());
    }

    @GetMapping("/history")
    public NotificationHistoryPage history(@RequestParam(defaultValue = "0") int page,
                                           @RequestParam(defaultValue = "20") int size) {
        return service.getHistory(page, size);
    }

    @GetMapping("/latest")
    public NotificationResponse latest() {
        return service.getLatestState();
    }
}
