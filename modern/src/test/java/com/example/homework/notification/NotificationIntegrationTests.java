package com.example.homework.notification;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.example.homework.notification.data.NotificationRepository;
import com.example.homework.notification.data.NotificationTransactionRepository;
import com.example.homework.notification.dto.NotificationResponse;
import com.example.homework.notification.sender.EmailSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.example.homework.notification.NotificationException.Reason.*;
import static com.example.homework.notification.NotificationType.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class NotificationIntegrationTests {

    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final String BASE = "/api/notifications";

    @Autowired
    private NotificationService service;
    @Autowired
    private NotificationRepository notifications;
    @Autowired
    private NotificationTransactionRepository notificationTransactions;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MockMvc mvc;
    @MockitoBean
    private Clock clock;
    @MockitoSpyBean
    private EmailSender emailSender;

    @BeforeEach
    void resetState() {
        jdbc.update("delete from notification_transaction");
        jdbc.update("delete from notification");
        AtomicLong clockCalls = new AtomicLong();
        when(clock.instant()).thenAnswer(invocation -> NOW.plusSeconds(clockCalls.getAndIncrement()));
    }

    @ParameterizedTest
    @EnumSource(NotificationType.class)
    void testSuccessfulDeliveryOfNotification(NotificationType type) {
        NotificationResponse response = service.processNotification(type, "buyer@example.com", "hello");
        assertThat(response.id().version()).isEqualTo(7);
        assertThat(response.notification().id().version()).isEqualTo(7);
        assertThat(response.notification().type()).isEqualTo(type);
        assertThat(response.notification().target()).isEqualTo("buyer@example.com");
        assertThat(response.notification().payload()).isEqualTo("hello");
        assertThat(response.notification().hash()).matches("[0-9a-f]{64}");
        assertThat(response.status()).isEqualTo(NotificationStatus.SENT);
        assertThat(response.blocked()).isFalse();
        assertThat(response.message()).isEqualTo("SENT");
        assertThat(response.createdAt()).isEqualTo(NOW);
        assertThat(response.updatedAt()).isEqualTo(NOW.plusSeconds(1));
        assertThat(service.getLatestState()).isEqualTo(response);
        assertThat(service.getHistory(0, 20).content()).containsExactly(response);
    }

    @Test
    void testSameNotificationContentIsNotDuplicatedInDatabase() {
        NotificationResponse first = service.processNotification(SMS, "buyer@example.com", "");
        NotificationResponse second = service.processNotification(SMS, "buyer@example.com", "");
        assertThat(first.notification()).isEqualTo(second.notification());
        assertThat(first.id()).isNotEqualTo(second.id());
        assertThat(notifications.count()).isEqualTo(1);
        assertThat(notificationTransactions.count()).isEqualTo(2);
    }

    @Test
    void testTargetIsTrimmedForNotificationTransaction() {
        String targetWithSpaces = " buyer@example.com ";
        String trimmedTarget = targetWithSpaces.trim();

        NotificationResponse result = service.processNotification(EMAIL, targetWithSpaces, "hello");

        verify(emailSender).send(trimmedTarget, "hello");
        assertThat(result.notification().target()).isEqualTo(trimmedTarget);
    }

    @Test
    void testTargetIsTrimmedForRateLimiting() {
        String targetWithSpaces = " buyer@example.com ";
        String trimmedTarget = targetWithSpaces.trim();

        for (int i = 0; i < 3; i++) {
            service.processNotification(EMAIL, trimmedTarget, "hello");
        }

        assertFailure(EMAIL, targetWithSpaces, RATE_LIMITED);
        assertThat(notifications.count()).isEqualTo(1);
    }

    @Test
    void testDifferentNotificationAreStoredSeparately() {
        var first = service.processNotification(SMS, "buyer", "hello");
        var changedType = service.processNotification(PUSH, "buyer", "hello");
        var changedPayload = service.processNotification(SMS, "buyer", "different");
        var changedTarget = service.processNotification(SMS, "other", "hello");
        assertThat(List.of(first, changedType, changedPayload, changedTarget))
                .extracting(response -> response.notification().id()).doesNotHaveDuplicates();
        assertThat(notifications.count()).isEqualTo(4);
    }

    @Test
    void testFailedRetriesReuseNotificationAndPersistEveryNotificationTransaction() {
        for (int i = 0; i < 3; i++) {
            assertFailure(EMAIL, "error@example.com", DELIVERY_FAILED);
        }
        assertThat(notifications.count()).isEqualTo(1);
        assertThat(notificationTransactions.count()).isEqualTo(3);
        assertThat(service.getHistory(0, 20).content())
                .extracting(NotificationResponse::status).containsOnly(NotificationStatus.FAILED);
        assertThat(service.getHistory(0, 20).content())
                .extracting(NotificationResponse::id).doesNotHaveDuplicates();
        assertThat(service.getLatestState().message()).isEqualTo("SMTP Timeout");
    }

    @Test
    void testThreeFailedNotificationTransactionsInRowTriggerSimpleRejectionPath() {
        for (int i = 0; i < 3; i++) {
            assertFailure(EMAIL, "error@example.com", DELIVERY_FAILED);
        }
        assertThat(service.processNotification(SMS, "other@example.com", "hello").status())
                .isEqualTo(NotificationStatus.SENT);

        when(clock.instant()).thenReturn(NOW.plusSeconds(86400));
        assertFailure(EMAIL, " error@example.com ", CIRCUIT_OPEN);
        assertThat(service.getLatestState().status()).isEqualTo(NotificationStatus.REJECTED);

        when(clock.instant()).thenReturn(NOW.plusSeconds(86400 + 120));
        assertFailure(EMAIL, "error@example.com", CIRCUIT_OPEN);
        assertThat(service.getLatestState().status()).isEqualTo(NotificationStatus.REJECTED);
        assertThat(notificationTransactions.count()).isEqualTo(6);
    }

    @Test
    void testFailuresAndSuccessesOfOtherNotificationsDoNotAffectSimpleRejectionPath() {
        AtomicLong clockCalls = new AtomicLong();
        when(clock.instant()).thenAnswer(invocation -> NOW.plusSeconds(clockCalls.getAndAdd(61)));

        assertFailure(EMAIL, "error", DELIVERY_FAILED);
        assertFailure(EMAIL, "error-other", DELIVERY_FAILED);
        assertThatThrownBy(() -> service.processNotification(EMAIL, "error", "different"))
                .isInstanceOfSatisfying(NotificationException.class,
                        exception -> assertThat(exception.reason()).isEqualTo(DELIVERY_FAILED));
        assertFailure(EMAIL, "error", DELIVERY_FAILED);
        assertThat(service.processNotification(SMS, "successful", "hello").status()).isEqualTo(NotificationStatus.SENT);
        assertThat(service.processNotification(EMAIL, "successful@example.com", "").status())
                .isEqualTo(NotificationStatus.SENT);
        assertFailure(EMAIL, "error", DELIVERY_FAILED);
        assertFailure(EMAIL, "error", CIRCUIT_OPEN);
        assertFailure(EMAIL, "error-other", DELIVERY_FAILED);
        assertThatThrownBy(() -> service.processNotification(EMAIL, "error", "different"))
                .isInstanceOfSatisfying(NotificationException.class,
                        exception -> assertThat(exception.reason()).isEqualTo(DELIVERY_FAILED));
        assertThat(service.processNotification(PUSH, "successful", "hello").status()).isEqualTo(NotificationStatus.SENT);
    }

    @Test
    void testSuccessResetsTheSameNotificationsFailureStreak() {
        AtomicLong clockCalls = new AtomicLong();
        when(clock.instant()).thenAnswer(invocation -> NOW.plusSeconds(clockCalls.getAndAdd(61)));

        doThrow(new DeliveryException("failure"))
                .doThrow(new DeliveryException("failure"))
                .doNothing()
                .doThrow(new DeliveryException("failure"))
                .doThrow(new DeliveryException("failure"))
                .doThrow(new DeliveryException("failure"))
                .when(emailSender).send("buyer", "hello");
        assertFailure(EMAIL, "buyer", DELIVERY_FAILED);
        assertFailure(EMAIL, "buyer", DELIVERY_FAILED);
        assertThat(service.processNotification(EMAIL, "buyer", "hello").status()).isEqualTo(NotificationStatus.SENT);
        assertFailure(EMAIL, "buyer", DELIVERY_FAILED);
        assertFailure(EMAIL, "buyer", DELIVERY_FAILED);
        assertFailure(EMAIL, "buyer", DELIVERY_FAILED);
        assertFailure(EMAIL, "buyer", CIRCUIT_OPEN);
    }

    @Test
    void testRecipientRateLimitCountsTransactionsAndIncludesExactMinuteBoundary() {
        for (int i = 0; i < 3; i++) {
            service.processNotification(SMS, "buyer@example.com", "");
        }
        assertFailure(SMS, "buyer@example.com", RATE_LIMITED);
        when(clock.instant()).thenReturn(NOW.plusSeconds(60));
        assertFailure(SMS, "buyer@example.com", RATE_LIMITED);
        when(clock.instant()).thenReturn(NOW.plusSeconds(60).plusMillis(1));
        service.processNotification(SMS, "buyer@example.com", "");
        assertThat(notifications.count()).isEqualTo(1);
        assertThat(notificationTransactions.count()).isEqualTo(4);
    }

    @Test
    void testRecipientRateLimitsAreIndependentAcrossChannelsAndTargets() {
        for (NotificationType type : NotificationType.values()) {
            for (int i = 0; i < 3; i++) {
                assertThat(service.processNotification(type, "buyer", "payload-" + i).status())
                        .isEqualTo(NotificationStatus.SENT);
            }
            assertFailure(type, "buyer", RATE_LIMITED);
        }
        assertThat(service.processNotification(EMAIL, "other", "hello").status()).isEqualTo(NotificationStatus.SENT);
        assertThat(notificationTransactions.count()).isEqualTo(10);
    }

    @Test
    void testFailedAndRejectedNotificationTransactionsCountTowardRecipientLimit() {
        assertFailure(EMAIL, "error", DELIVERY_FAILED);
        assertFailure(EMAIL, "error", DELIVERY_FAILED);
        assertFailure(EMAIL, "error", DELIVERY_FAILED);
        assertFailure(EMAIL, "error", RATE_LIMITED);

        when(clock.instant()).thenReturn(NOW.plusSeconds(120));

        for (int i = 0; i < 3; i++) {
            assertFailure(EMAIL, "error", CIRCUIT_OPEN);
        }
        assertFailure(EMAIL, "error", RATE_LIMITED);
    }

    @Test
    void policyPrecedenceRemainsExplicit() {
        assertFailure(SMS, " User-BLOCKED@example.com ", BLOCKED);
        assertThat(notificationTransactions.count()).isZero();
        assertThat(notifications.count()).isZero();
        for (int i = 0; i < 3; i++) {
            assertFailure(EMAIL, "error", DELIVERY_FAILED);
        }
        assertFailure(SMS, "BLOCKED", BLOCKED);
        assertFailure(EMAIL, "error", RATE_LIMITED);
        when(clock.instant()).thenReturn(NOW.plusSeconds(120));
        assertFailure(EMAIL, "error", CIRCUIT_OPEN);
        assertThat(notificationTransactions.count()).isEqualTo(4);
    }

    @Test
    void historyPagesAreOrderedByCreatedAtDescending() {
        List<NotificationResponse> sent = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            when(clock.instant()).thenReturn(NOW.plusSeconds(25 - i));
            sent.add(service.processNotification(SMS, "buyer-" + i, "hello"));
        }
        var first = service.getHistory(0, 20);
        assertThat(first.content()).containsExactlyElementsOf(sent.subList(0, 20));
        assertThat(first.totalElements()).isEqualTo(25);
        assertThat(first.totalPages()).isEqualTo(2);
        assertThat(first.page()).isZero();
        assertThat(first.size()).isEqualTo(20);
        assertThat(service.getHistory(1, 20).content()).containsExactlyElementsOf(sent.subList(20, 25));
        assertThat(service.getHistory(2, 20).content()).isEmpty();
        assertThat(service.getLatestState()).isEqualTo(sent.getFirst());
    }

    @Test
    void unexpectedSenderFailureRollsBackBothEntities() {
        doThrow(new IllegalStateException("Unexpected sender bug")).when(emailSender).send(anyString(), anyString());
        assertThatThrownBy(() -> service.processNotification(EMAIL, "buyer", ""))
                .isInstanceOf(IllegalStateException.class).hasMessage("Unexpected sender bug");
        assertThat(notifications.count()).isZero();
        assertThat(notificationTransactions.count()).isZero();
        assertThat(service.getLatestState()).isNull();
    }

    @Test
    void synchronizedProcessingIncludesTransactionCommit() throws Exception {
        CountDownLatch committing = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        doAnswer(invocation -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    committing.countDown();
                    try {
                        assertThat(allowCommit.await(10, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted while waiting to commit", exception);
                    }
                }
            });
            return invocation.callRealMethod();
        }).when(emailSender).send(anyString(), anyString());
        try (var executor = Executors.newFixedThreadPool(2)) {
            try {
                var first = executor.submit(() -> service.processNotification(EMAIL, "first", ""));
                assertThat(committing.await(10, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> {
                    secondStarted.countDown();
                    return service.processNotification(SMS, "second", "");
                });
                assertThat(secondStarted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> second.get(250, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                allowCommit.countDown();
                assertThat(first.get(10, TimeUnit.SECONDS).status()).isEqualTo(NotificationStatus.SENT);
                assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(service.getLatestState());
                assertThat(notificationTransactions.count()).isEqualTo(2);
            } finally {
                allowCommit.countDown();
            }
        }
    }

    @Test
    void endpointsReturnTransactionsAndNestedDetails() throws Exception {
        mvc.perform(post(BASE + "/send").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":" email ","target":" buyer@example.com ","payload":"hello"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").isString())
                .andExpect(jsonPath("$.status").value("SENT"))
                .andExpect(jsonPath("$.blocked").value(false))
                .andExpect(jsonPath("$.message").value("SENT"))
                .andExpect(jsonPath("$.createdAt").value(NOW.toString()))
                .andExpect(jsonPath("$.updatedAt").value(NOW.plusSeconds(1).toString()))
                .andExpect(jsonPath("$.notification.id").isString())
                .andExpect(jsonPath("$.notification.type").value("EMAIL"))
                .andExpect(jsonPath("$.notification.target").value("buyer@example.com"))
                .andExpect(jsonPath("$.notification.payload").value("hello"))
                .andExpect(jsonPath("$.notification.hash").value(
                        NotificationHash.calculate(EMAIL, "buyer@example.com", "hello")));
        mvc.perform(get(BASE + "/history")).andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].status").value("SENT"))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20));
        mvc.perform(get(BASE + "/latest")).andExpect(status().isOk())
                .andExpect(jsonPath("$.notification.type").value("EMAIL"));
        mvc.perform(get(BASE + "/history").param("page", "1").param("size", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty());
    }

    @Test
    void emptyReadEndpointsAreExplicit() throws Exception {
        mvc.perform(get(BASE + "/history")).andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.totalPages").value(0));
        mvc.perform(get(BASE + "/latest")).andExpect(status().isOk()).andExpect(content().string(""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}", "{\"type\":\"FAX\",\"target\":\"buyer\"}", "{\"type\":\"\",\"target\":\"buyer\"}",
            "{\"type\":\" \",\"target\":\"buyer\"}", "{\"type\":null,\"target\":\"buyer\"}",
            "{\"type\":1,\"target\":\"buyer\"}", "{\"type\":\"EMAIL\",\"target\":\" \"}",
            "{\"type\":\"EMAIL\",\"target\":null}",
            "{\"type\":\"EMAIL\",\"target\":\"buyer\"}",
            "{\"type\":\"EMAIL\",\"target\":\"buyer\",\"payload\":null}", "null", "{broken"
    })
    void invalidRequestsReturn400WithoutPersistence(String body) throws Exception {
        mvc.perform(post(BASE + "/send").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").isString());
        assertThat(notifications.count()).isZero();
        assertThat(notificationTransactions.count()).isZero();
    }

    @Test
    void oversizedTargetReturns400WithoutPersistence() throws Exception {
        sendRequest("EMAIL", "x".repeat(256))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        assertThat(notifications.count()).isZero();
        assertThat(notificationTransactions.count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"page=-1", "size=0", "size=101", "size=-1", "page=abc", "size=abc"})
    void invalidPaginationReturns400(String query) throws Exception {
        mvc.perform(get(BASE + "/history?" + query)).andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void invalidTypesNeverConsumeRecipientQuota() throws Exception {
        for (int i = 0; i < 4; i++) {
            sendRequest("FAX", "buyer").andExpect(status().isBadRequest());
        }
        for (int i = 0; i < 3; i++) {
            sendRequest("SMS", "buyer").andExpect(status().isOk());
        }
        assertThat(notifications.count()).isEqualTo(1);
        assertThat(notificationTransactions.count()).isEqualTo(3);
        mvc.perform(get(BASE + "/history").param("size", "100"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.size").value(100));
    }

    @Test
    void errorsHaveExpectedHttpStatusesAndDurableOutcomes() throws Exception {
        sendRequest("SMS", "BLOCKED").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("BLOCKED"));
        for (int i = 0; i < 3; i++) {
            sendRequest("EMAIL", "error").andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("DELIVERY_FAILED"));
        }
        sendRequest("EMAIL", "error").andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        sendRequest("SMS", "error").andExpect(status().isOk());
        when(clock.instant()).thenReturn(NOW.plusSeconds(120));
        sendRequest("EMAIL", "error").andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CIRCUIT_OPEN"));
        assertThat(notificationTransactions.count()).isEqualTo(5);
        assertThat(service.getLatestState().status()).isEqualTo(NotificationStatus.REJECTED);
    }

    @Test
    void controllerDeclaresOnlyThreeEndpoints() {
        assertThat(NotificationController.class.getDeclaredMethods())
                .extracting(java.lang.reflect.Method::getName).containsExactlyInAnyOrder("send", "history", "latest");
    }

    private org.springframework.test.web.servlet.ResultActions sendRequest(String type, String target) throws Exception {
        return mvc.perform(post(BASE + "/send").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"type":"%s","target":"%s","payload":"hello"}
                        """.formatted(type, target)));
    }

    private void assertFailure(NotificationType type, String target, NotificationException.Reason reason) {
        assertThatThrownBy(() -> service.processNotification(type, target, "hello"))
                .isInstanceOfSatisfying(NotificationException.class,
                        exception -> assertThat(exception.reason()).isEqualTo(reason));
    }
}
