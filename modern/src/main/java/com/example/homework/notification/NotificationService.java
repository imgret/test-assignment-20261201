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
    private final NotificationTransactionRepository attempts;
    private final Map<NotificationType, NotificationSender> senders;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public NotificationService(NotificationRepository notifications, NotificationTransactionRepository attempts,
                               List<NotificationSender> senders, Clock clock,
                               PlatformTransactionManager transactionManager) {
        this.notifications = notifications;
        this.attempts = attempts;
        this.senders = senders.stream().collect(Collectors.toUnmodifiableMap(
                NotificationSender::type, Function.identity()));
        for (NotificationType type : NotificationType.values()) {
            if (!this.senders.containsKey(type)) {
                throw new IllegalStateException("Missing notification sender for " + type);
            }
        }
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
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
        String safeTarget = target == null ? "" : target.trim();
        String safePayload = payload == null ? "" : payload;
        if (type == null) {
            throw new NotificationException(INVALID_INPUT, "Type is mandatory.");
        }
        if (safeTarget.isEmpty()) {
            throw new NotificationException(INVALID_INPUT, "Target is mandatory.");
        }
        if (safeTarget.length() > 255) {
            throw new NotificationException(INVALID_INPUT, "Target exceeds the maximum length.");
        }

        Instant now = clock.instant();
        if (safeTarget.toLowerCase(Locale.ROOT).contains("blocked")) {
            throw new NotificationException(BLOCKED, "Recipient is blocked.");
        }
        if (attempts.countByNotificationTargetAndCreatedAtGreaterThanEqual(safeTarget, now.minus(RATE_WINDOW))
                >= MAX_RECENT_ATTEMPTS) {
            throw new NotificationException(RATE_LIMITED, "Recipient is rate-limited.");
        }

        var outcomes = attempts.findTop3ByStatusInOrderByCreatedAtDesc(
                List.of(NotificationStatus.SENT, NotificationStatus.FAILED));
        boolean circuitOpen = outcomes.size() == MAX_FAILURES
                && outcomes.stream().allMatch(attempt -> attempt.status() == NotificationStatus.FAILED);
        String hash = NotificationHash.calculate(type, safeTarget, safePayload);
        Notification notification = notifications.findByHash(hash).orElseGet(
                () -> notifications.save(new Notification(type, safeTarget, safePayload, hash)));
        NotificationTransaction attempt = attempts.save(new NotificationTransaction(notification, now));
        if (circuitOpen) {
            attempt.complete(NotificationStatus.REJECTED, CIRCUIT_MESSAGE, clock.instant());
            log.warn("Notification transaction {} rejected: circuit open", attempt.id());
            throw new NotificationException(CIRCUIT_OPEN, CIRCUIT_MESSAGE);
        }
        NotificationSender sender = senders.get(type);
        try {
            sender.send(safeTarget, safePayload);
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
        var history = attempts.findAllByOrderByCreatedAtDesc(PageRequest.of(page, size));
        return new NotificationHistoryPage(history.stream().map(NotificationTransaction::toResponse).toList(),
                page, size, history.getTotalElements(), history.getTotalPages());
    }

    @Transactional(readOnly = true)
    public NotificationResponse getLatestState() {
        return attempts.findFirstByOrderByCreatedAtDesc().map(NotificationTransaction::toResponse).orElse(null);
    }

    private record DispatchResult(NotificationResponse response, NotificationException failure) {
    }
}
