package com.example.homework.notification.data;

import java.util.Optional;
import java.util.UUID;

import com.example.homework.notification.entity.Notification;
import org.springframework.data.jpa.repository.JpaRepository;

public interface NotificationRepository extends JpaRepository<Notification, UUID> {

    Optional<Notification> findByHash(String hash);
}
