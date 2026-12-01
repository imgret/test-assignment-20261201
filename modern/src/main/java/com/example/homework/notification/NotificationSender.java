package com.example.homework.notification;

public interface NotificationSender {

    NotificationType type();

    void send(String target, String payload);
}
