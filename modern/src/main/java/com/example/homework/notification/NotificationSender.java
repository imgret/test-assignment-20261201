package com.example.homework.notification;

public interface NotificationSender {

    enum Type { EMAIL, SMS, PUSH }

    Type type();

    void send(String target, String payload);
}
