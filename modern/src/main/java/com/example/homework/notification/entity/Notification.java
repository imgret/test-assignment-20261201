package com.example.homework.notification.entity;

import java.util.UUID;

import com.example.homework.notification.NotificationType;
import com.example.homework.notification.dto.NotificationDetails;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import org.hibernate.annotations.UuidGenerator;

@Entity
public class Notification {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private NotificationType type;
    @Column(nullable = false, updatable = false)
    private String target;
    @Lob
    @Column(nullable = false, updatable = false)
    private String payload;
    @Column(nullable = false, unique = true, length = 64, updatable = false)
    private String hash;

    protected Notification() {
    }

    public Notification(NotificationType type, String target, String payload, String hash) {
        this.type = type;
        this.target = target;
        this.payload = payload;
        this.hash = hash;
    }

    public NotificationDetails toResponse() {
        return new NotificationDetails(id, type, target, payload, hash);
    }
}
