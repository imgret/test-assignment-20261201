package com.example.homework.notification;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static com.example.homework.notification.NotificationException.Reason.BLOCKED;
import static com.example.homework.notification.NotificationException.Reason.CIRCUIT_OPEN;
import static com.example.homework.notification.NotificationException.Reason.DELIVERY_FAILED;
import static com.example.homework.notification.NotificationException.Reason.INVALID_INPUT;
import static com.example.homework.notification.NotificationException.Reason.RATE_LIMITED;
import static com.example.homework.notification.NotificationException.Reason.UNSUPPORTED_TYPE;

@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    private static final int MAX_RECENT_ATTEMPTS = 3;
    private static final int MAX_FAILURES = 3;
    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);
    private static final String CIRCUIT_MESSAGE = "Circuit breaker OPEN via database state.";

    private final NotificationRepository notifications;
    private final Map<String, NotificationSender> senders;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public NotificationService(NotificationRepository notifications,
                               List<NotificationSender> senders, Clock clock,
                               PlatformTransactionManager transactionManager) {
        this.notifications = notifications;
        this.senders = senders.stream().collect(Collectors.toUnmodifiableMap(
                sender -> sender.type().name(), Function.identity()));
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public synchronized NotificationResponse processNotification(String type, String target, String payload) {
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

    private NotificationResponse processDispatch(String type, String target, String payload) {
        String safeType = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        String safeTarget = target == null ? "" : target.trim();
        String safePayload = payload == null ? "" : payload;
        if (safeTarget.isEmpty()) {
            throw new NotificationException(INVALID_INPUT, "Target is mandatory.");
        }
        if (safeType.length() > 32 || safeTarget.length() > 255) {
            throw new NotificationException(INVALID_INPUT, "Type or target exceeds the maximum length.");
        }

        Instant now = clock.instant();
        if (safeTarget.toLowerCase(Locale.ROOT).contains("blocked")) {
            throw new NotificationException(BLOCKED, "Recipient is blocked.");
        }
        if (notifications.countByTargetAndCreatedAtGreaterThanEqual(safeTarget, now.minus(RATE_WINDOW))
                >= MAX_RECENT_ATTEMPTS) {
            throw new NotificationException(RATE_LIMITED, "Recipient is rate-limited.");
        }

        var latest = notifications.findFirstByOrderByIdDesc();
        int failureCount = latest.map(Notification::failureCount).orElse(0);
        long dispatchCount = latest.map(Notification::dispatchCount).orElse(0L) + 1;
        Notification notification = notifications.save(new Notification(safeType, safeTarget, safePayload,
                failureCount, dispatchCount, now));
        if (failureCount >= MAX_FAILURES) {
            notification.complete(NotificationStatus.REJECTED, failureCount, CIRCUIT_MESSAGE, clock.instant());
            log.warn("Notification {} rejected: circuit open", notification.id());
            throw new NotificationException(CIRCUIT_OPEN, CIRCUIT_MESSAGE);
        }
        NotificationSender sender = senders.get(safeType);
        if (sender == null) {
            String message = "Unsupported type: " + safeType;
            notification.complete(NotificationStatus.UNSUPPORTED, failureCount, message, clock.instant());
            log.warn("Notification {} rejected: unsupported type", notification.id());
            throw new NotificationException(UNSUPPORTED_TYPE, message);
        }
        try {
            sender.send(safeTarget, safePayload);
        } catch (DeliveryException exception) {
            notification.complete(NotificationStatus.FAILED, failureCount + 1, exception.getMessage(), clock.instant());
            log.warn("Notification {} delivery failed", notification.id());
            throw new NotificationException(DELIVERY_FAILED, exception.getMessage(), exception);
        }
        notification.complete(NotificationStatus.SENT, 0, "SENT", clock.instant());
        return notification.toResponse();
    }

    @Transactional(readOnly = true)
    public List<NotificationResponse> getHistory() {
        return notifications.findTop20ByOrderByIdDesc().stream().map(Notification::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public NotificationResponse getLatestState() {
        return notifications.findFirstByOrderByIdDesc().map(Notification::toResponse).orElse(null);
    }

    private record DispatchResult(NotificationResponse response, NotificationException failure) {
    }
}
