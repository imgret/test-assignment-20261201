package com.example.homework.notification;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.example.homework.notification.data.NotificationRepository;
import com.example.homework.notification.data.NotificationTransactionRepository;
import com.example.homework.notification.dto.NotificationHistoryPage;
import com.example.homework.notification.dto.NotificationResponse;
import com.example.homework.notification.entity.Notification;
import com.example.homework.notification.entity.NotificationTransaction;
import com.example.homework.notification.sender.NotificationSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static com.example.homework.notification.NotificationException.Reason.BLOCKED;
import static com.example.homework.notification.NotificationException.Reason.CIRCUIT_OPEN;
import static com.example.homework.notification.NotificationException.Reason.DELIVERY_FAILED;
import static com.example.homework.notification.NotificationException.Reason.INVALID_INPUT;
import static com.example.homework.notification.NotificationException.Reason.RATE_LIMITED;

@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    private static final int MAX_RECENT_ATTEMPTS = 3;
    private static final int MAX_FAILURES = 3;
    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);
    private static final String CIRCUIT_MESSAGE = "Circuit breaker OPEN via database state.";

    private final NotificationRepository notifications;
    private final NotificationTransactionRepository notificationTransactions;
    private final Map<NotificationType, NotificationSender> senders;
    private final Clock clock;
    private final TransactionTemplate transaction;

    @Autowired
    public NotificationService(
            NotificationRepository notifications, NotificationTransactionRepository notificationTransactions,
            List<NotificationSender> senders, Clock clock, PlatformTransactionManager transactionManager
    ) {
        this.notifications = notifications;
        this.notificationTransactions = notificationTransactions;
        this.senders = senders.stream()
                .collect(Collectors.toUnmodifiableMap(NotificationSender::type, Function.identity()));
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);

        for (NotificationType type : NotificationType.values()) {
            if (!this.senders.containsKey(type)) {
                throw new IllegalStateException("Missing notification sender for " + type);
            }
        }
    }

    public synchronized NotificationResponse processNotification(NotificationType type, String target, String payload) {
        // Commit before releasing the monitor, including audit records for expected failures.
        DispatchResult result = transaction.execute(status -> {
            try {
                return new DispatchResult(processDispatch(type, target, payload), null);
            } catch (NotificationException exception) {
                return new DispatchResult(null, exception);
            }
        });
        if (result.failure() != null) {
            throw result.failure();
        }
        return result.response();
    }

    private NotificationResponse processDispatch(NotificationType type, String target, String payload) {
        Instant now = clock.instant();
        String trimmedTarget = target.trim();
        if (trimmedTarget.toLowerCase(Locale.ROOT).contains("blocked")) {
            throw new NotificationException(BLOCKED, "Recipient is blocked.");
        }
        long recentNotificationTransactions = notificationTransactions
                .countByNotificationTypeAndNotificationTargetAndCreatedAtGreaterThanEqual(
                        type, trimmedTarget, now.minus(RATE_WINDOW));
        if (recentNotificationTransactions >= MAX_RECENT_ATTEMPTS) {
            throw new NotificationException(RATE_LIMITED, "Recipient is rate-limited.");
        }

        String hash = NotificationHash.calculate(type, trimmedTarget, payload);
        List<NotificationTransaction> outcomes = notificationTransactions
                .findTop3ByNotificationHashAndStatusInOrderByCreatedAtDesc(
                        hash, List.of(NotificationStatus.SENT, NotificationStatus.FAILED));
        boolean circuitOpen = outcomes.size() == MAX_FAILURES
                && outcomes.stream().allMatch(attempt -> attempt.status() == NotificationStatus.FAILED);
        Notification notification = notifications.findByHash(hash)
                .orElseGet(() -> notifications.save(new Notification(type, trimmedTarget, payload, hash)));

        NotificationTransaction attempt = notificationTransactions.save(new NotificationTransaction(notification, now));

        if (circuitOpen) {
            attempt.complete(NotificationStatus.REJECTED, CIRCUIT_MESSAGE, clock.instant());
            log.warn("Notification transaction {} rejected: circuit open", attempt.id());
            throw new NotificationException(CIRCUIT_OPEN, CIRCUIT_MESSAGE);
        }

        NotificationSender sender = senders.get(type);
        try {
            sender.send(trimmedTarget, payload);
        } catch (DeliveryException exception) {
            attempt.complete(NotificationStatus.FAILED, exception.getMessage(), clock.instant());
            log.warn("Notification transaction {} delivery failed", attempt.id());
            throw new NotificationException(DELIVERY_FAILED, exception.getMessage(), exception);
        }
        attempt.complete(NotificationStatus.SENT, "SENT", clock.instant());
        return attempt.toResponse();
    }

    @Transactional(readOnly = true)
    public NotificationHistoryPage getHistory(int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new NotificationException(INVALID_INPUT, "Page must be non-negative and size must be between 1 and 100.");
        }
        var history = notificationTransactions.findAllByOrderByCreatedAtDesc(PageRequest.of(page, size));
        return new NotificationHistoryPage(
                history.stream().map(NotificationTransaction::toResponse).toList(),
                page, size, history.getTotalElements(), history.getTotalPages()
        );
    }

    @Transactional(readOnly = true)
    public NotificationResponse getLatestState() {
        return notificationTransactions.findFirstByOrderByCreatedAtDesc()
                .map(NotificationTransaction::toResponse).orElse(null);
    }

    private record DispatchResult(NotificationResponse response, NotificationException failure) {
    }
}
