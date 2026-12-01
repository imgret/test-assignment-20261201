package com.example.homework.notification.entity;

import java.time.Instant;
import java.util.UUID;

import com.example.homework.notification.NotificationStatus;
import com.example.homework.notification.dto.NotificationResponse;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import org.hibernate.annotations.UuidGenerator;

@Entity
public class NotificationTransaction {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "notification_id", nullable = false, updatable = false)
    private Notification notification;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private NotificationStatus status;
    @Column(nullable = false, updatable = false)
    private boolean blocked;
    @Column(nullable = false)
    private String message;
    @Column(nullable = false, updatable = false)
    private Instant createdAt;
    @Column(nullable = false)
    private Instant updatedAt;

    protected NotificationTransaction() {
    }

   public NotificationTransaction(Notification notification, Instant now) {
        this.notification = notification;
        this.status = NotificationStatus.NEW;
        this.message = "START";
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void complete(NotificationStatus status, String message, Instant now) {
        this.status = status;
        this.message = message.length() <= 255 ? message : message.substring(0, 255);
        this.updatedAt = now;
    }

    public NotificationStatus status() {
        return status;
    }

    public UUID id() {
        return id;
    }

    public NotificationResponse toResponse() {
        return new NotificationResponse(id, status, blocked, message, createdAt, updatedAt,
                notification.toResponse());
    }
}
