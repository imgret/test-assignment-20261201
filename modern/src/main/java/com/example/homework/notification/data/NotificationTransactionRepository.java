package com.example.homework.notification.data;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.example.homework.notification.NotificationStatus;
import com.example.homework.notification.NotificationType;
import com.example.homework.notification.entity.NotificationTransaction;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

public interface NotificationTransactionRepository extends JpaRepository<NotificationTransaction, UUID> {

    long countByNotificationTypeAndNotificationTargetAndCreatedAtGreaterThanEqual(
            NotificationType type, String target, Instant since);

    List<NotificationTransaction> findTop3ByNotificationHashAndStatusInOrderByCreatedAtDesc(
            String hash, Collection<NotificationStatus> statuses);

    @EntityGraph(attributePaths = "notification")
    Optional<NotificationTransaction> findFirstByOrderByCreatedAtDesc();

    @EntityGraph(attributePaths = "notification")
    Page<NotificationTransaction> findAllByOrderByCreatedAtDesc(Pageable pageable);
}
