package com.example.homework.notification;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;

@Entity
public class Notification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false, length = 32, updatable = false)
    private String type;
    @Column(nullable = false, updatable = false)
    private String target;
    @Lob
    @Column(nullable = false, updatable = false)
    private String payload;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private NotificationStatus status;
    @Column(nullable = false)
    private int failureCount;
    @Column(nullable = false, updatable = false)
    private long dispatchCount;
    @Column(nullable = false, updatable = false)
    private boolean blocked;
    @Column(nullable = false)
    private String message;
    @Column(nullable = false, updatable = false)
    private Instant createdAt;
    @Column(nullable = false)
    private Instant updatedAt;

    protected Notification() {
    }

    Notification(String type, String target, String payload, int failureCount,
                 long dispatchCount, Instant now) {
        this.type = type;
        this.target = target;
        this.payload = payload;
        this.failureCount = failureCount;
        this.dispatchCount = dispatchCount;
        this.status = NotificationStatus.NEW;
        this.message = "START";
        this.createdAt = now;
        this.updatedAt = now;
    }

    void complete(NotificationStatus status, int failureCount, String message, Instant now) {
        this.status = status;
        this.failureCount = failureCount;
        this.message = message.length() <= 255 ? message : message.substring(0, 255);
        this.updatedAt = now;
    }

    long id() {
        return id;
    }

    int failureCount() {
        return failureCount;
    }

    long dispatchCount() {
        return dispatchCount;
    }

    NotificationResponse toResponse() {
        return new NotificationResponse(id, type, target, payload, status.code(),
                failureCount, dispatchCount, blocked ? "Y" : "N", message, createdAt, updatedAt);
    }
}
