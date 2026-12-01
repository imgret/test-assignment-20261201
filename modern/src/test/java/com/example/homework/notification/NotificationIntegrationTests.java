package com.example.homework.notification;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class NotificationIntegrationTests {

    private static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    private static final String BASE = "/api/legacy/notifications";

    @Autowired
    private NotificationService service;
    @Autowired
    private NotificationRepository notifications;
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
        jdbc.update("delete from notification");
        when(clock.instant()).thenReturn(NOW);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EMAIL", "SMS", "PUSH"})
    void supportedChannelsAreStoredAsSent(String type) {
        NotificationResponse response = service.processNotification(type, "buyer@example.com", "hello");

        assertThat(response.id()).isPositive();
        assertThat(response.type()).isEqualTo(type);
        assertThat(response.target()).isEqualTo("buyer@example.com");
        assertThat(response.payload()).isEqualTo("hello");
        assertThat(response.status()).isEqualTo("S");
        assertThat(response.blocked()).isEqualTo("N");
        assertThat(response.message()).isEqualTo("SENT");
        assertThat(response.failureCount()).isZero();
        assertThat(response.dispatchCount()).isEqualTo(1);
        assertThat(response.createdAt()).isEqualTo(NOW);
        assertThat(response.updatedAt()).isEqualTo(NOW);
        assertThat(service.getLatestState()).isEqualTo(response);
        assertThat(service.getHistory()).containsExactly(response);
    }

    @Test
    void normalizationAndNullPayloadMatchLegacyBehavior() {
        NotificationResponse response = service.processNotification(" email ", " buyer@example.com ", null);

        assertThat(response.type()).isEqualTo("EMAIL");
        assertThat(response.target()).isEqualTo("buyer@example.com");
        assertThat(response.payload()).isEmpty();
    }

    @Test
    void emailFailureSimulationRemainsCaseSensitive() {
        assertThat(service.processNotification("EMAIL", "ERROR@example.com", "hello").status()).isEqualTo("S");
        assertFailure("EMAIL", "error@example.com", DELIVERY_FAILED);
        assertThat(service.getLatestState().message()).isEqualTo("SMTP Timeout");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void missingTargetIsRejectedWithoutAnAttempt(String target) {
        assertFailure("EMAIL", target, INVALID_INPUT);
        assertThat(notifications.count()).isZero();
    }

    @Test
    void overlongInputsAreRejectedBeforePersistence() {
        assertFailure("X".repeat(33), "buyer@example.com", INVALID_INPUT);
        assertFailure("EMAIL", "x".repeat(256), INVALID_INPUT);
        assertThat(notifications.count()).isZero();
    }

    @Test
    void blockedRecipientIsRejectedBeforeDispatch() {
        assertFailure("SMS", " User-BLOCKED@example.com ", BLOCKED);
        assertThat(notifications.count()).isZero();
        assertThat(service.processNotification("SMS", "buyer@example.com", "hello").dispatchCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"FAX", " fax "})
    void unsupportedTypesAreDurablyRecorded(String type) {
        assertFailure(type, "ops@example.com", UNSUPPORTED_TYPE);

        NotificationResponse latest = service.getLatestState();
        assertThat(latest.status()).isEqualTo("U");
        assertThat(latest.failureCount()).isZero();
        assertThat(latest.dispatchCount()).isEqualTo(1);
        assertThat(latest.message()).isEqualTo("Unsupported type: " + latest.type());
        assertThat(notifications.count()).isEqualTo(1);
    }

    @Test
    void failuresPersistAndThreeConsecutiveFailuresPermanentlyOpenTheGlobalCircuit() {
        for (int i = 1; i <= 3; i++) {
            assertFailure("EMAIL", "error@example.com", DELIVERY_FAILED);
            assertThat(service.getLatestState().failureCount()).isEqualTo(i);
            assertThat(service.getLatestState().status()).isEqualTo("E");
        }

        assertFailure("SMS", "different@example.com", CIRCUIT_OPEN);
        NotificationResponse rejected = service.getLatestState();
        assertThat(rejected.status()).isEqualTo("R");
        assertThat(rejected.failureCount()).isEqualTo(3);
        assertThat(rejected.dispatchCount()).isEqualTo(4);
        assertThat(rejected.message()).isEqualTo("Circuit breaker OPEN via database state.");

        when(clock.instant()).thenReturn(NOW.plusSeconds(86400));
        assertFailure("PUSH", "another@example.com", CIRCUIT_OPEN);
        assertThat(service.getLatestState().failureCount()).isEqualTo(3);
        assertThat(notifications.count()).isEqualTo(5);
    }

    @Test
    void successResetsFailuresButUnsupportedTypesDoNotChangeThem() {
        assertFailure("EMAIL", "error@example.com", DELIVERY_FAILED);
        assertFailure("FAX", "ops@example.com", UNSUPPORTED_TYPE);
        assertThat(service.getLatestState().failureCount()).isEqualTo(1);
        assertThat(service.processNotification("SMS", "buyer@example.com", "").failureCount()).isZero();
        assertFailure("EMAIL", "error@example.com", DELIVERY_FAILED);
        assertThat(service.getLatestState().failureCount()).isEqualTo(1);
    }

    @Test
    void rateLimitAllowsExactlyThreeAttemptsAndNormalizesRecipientWhitespace() {
        for (int i = 0; i < 3; i++) {
            service.processNotification("PUSH", "buyer@example.com", "");
        }
        assertFailure("PUSH", " buyer@example.com ", RATE_LIMITED);
        assertThat(notifications.count()).isEqualTo(3);
        assertThat(service.processNotification("PUSH", "other@example.com", "").dispatchCount()).isEqualTo(4);
    }

    @Test
    void rateWindowIncludesTheExactMinuteBoundaryAndExpiresAfterIt() {
        for (int i = 0; i < 3; i++) {
            service.processNotification("SMS", "buyer@example.com", "");
        }
        when(clock.instant()).thenReturn(NOW.plusSeconds(60));
        assertFailure("SMS", "buyer@example.com", RATE_LIMITED);

        when(clock.instant()).thenReturn(NOW.plusSeconds(60).plusMillis(1));
        assertThat(service.processNotification("SMS", "buyer@example.com", "").status()).isEqualTo("S");
    }

    @Test
    void failedAndUnsupportedAttemptsAlsoCountTowardsRateLimit() {
        assertFailure("EMAIL", "error@example.com", DELIVERY_FAILED);
        assertFailure("FAX", "error@example.com", UNSUPPORTED_TYPE);
        assertFailure("FAX", "error@example.com", UNSUPPORTED_TYPE);
        assertFailure("SMS", "error@example.com", RATE_LIMITED);
        assertThat(notifications.count()).isEqualTo(3);
    }

    @Test
    void policyChecksKeepTheirLegacyPrecedence() {
        for (int i = 0; i < 3; i++) {
            assertFailure("EMAIL", "error@example.com", DELIVERY_FAILED);
        }
        assertFailure("FAX", "blocked@example.com", BLOCKED);
        assertFailure("FAX", "error@example.com", RATE_LIMITED);
        assertFailure("FAX", "other@example.com", CIRCUIT_OPEN);
        assertThat(service.getLatestState().status()).isEqualTo("R");
        assertThat(notifications.count()).isEqualTo(4);
    }

    @Test
    void historyContainsOnlyTheNewestTwentyAttempts() {
        List<NotificationResponse> sent = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            sent.add(service.processNotification("SMS", "buyer-" + i, "hello"));
        }
        assertThat(service.getHistory()).containsExactlyElementsOf(sent.subList(5, 25).reversed());
        assertThat(service.getLatestState()).isEqualTo(sent.getLast());
    }

    @Test
    void unexpectedSenderFailuresRollBackRatherThanCommittingIncompleteAttempts() {
        doThrow(new IllegalStateException("Unexpected sender bug")).when(emailSender).send(anyString(), anyString());

        assertThatThrownBy(() -> service.processNotification("EMAIL", "buyer@example.com", ""))
                .isInstanceOf(IllegalStateException.class).hasMessage("Unexpected sender bug");

        assertThat(notifications.count()).isZero();
        assertThat(service.getLatestState()).isNull();
        assertThat(service.processNotification("SMS", "buyer@example.com", "").dispatchCount()).isEqualTo(1);
    }

    @Test
    void migratedSchemaDoesNotContainDispatchStateTable() {
        assertThat(jdbc.queryForObject("""
                select count(*) from information_schema.tables
                where table_schema = 'PUBLIC' and table_name = 'DISPATCH_STATE'
                """, Integer.class)).isZero();
    }

    @Test
    void concurrentRequestsCannotBypassTheRecipientLimit() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var futures = java.util.stream.IntStream.range(0, 8).mapToObj(index -> executor.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    service.processNotification("SMS", "shared@example.com", "");
                    return "SENT";
                } catch (NotificationException exception) {
                    assertThat(exception.reason()).isEqualTo(RATE_LIMITED);
                    return "RATE_LIMITED";
                }
            })).toList();
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (var future : futures) {
                outcomes.add(future.get(20, TimeUnit.SECONDS));
            }
            assertThat(outcomes).containsExactlyInAnyOrder(
                    "SENT", "SENT", "SENT", "RATE_LIMITED", "RATE_LIMITED",
                    "RATE_LIMITED", "RATE_LIMITED", "RATE_LIMITED");
        }
        assertThat(notifications.count()).isEqualTo(3);
        assertThat(service.getHistory()).extracting(NotificationResponse::dispatchCount).containsExactly(3L, 2L, 1L);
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
                var first = executor.submit(() -> service.processNotification("EMAIL", "first@example.com", ""));
                assertThat(committing.await(10, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> {
                    secondStarted.countDown();
                    return service.processNotification("SMS", "second@example.com", "");
                });
                assertThat(secondStarted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> second.get(250, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                allowCommit.countDown();
                assertThat(first.get(10, TimeUnit.SECONDS).dispatchCount()).isEqualTo(1);
                assertThat(second.get(10, TimeUnit.SECONDS).dispatchCount()).isEqualTo(2);
            } finally {
                allowCommit.countDown();
            }
        }
    }

    @Test
    void concurrentDistinctRecipientsHaveUniqueIdsAndConsistentGlobalCounters() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var futures = java.util.stream.IntStream.range(0, 12).mapToObj(index -> executor.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return service.processNotification("SMS", "buyer-" + index, "");
            })).toList();
            start.countDown();
            List<NotificationResponse> responses = new ArrayList<>();
            for (var future : futures) {
                responses.add(future.get(20, TimeUnit.SECONDS));
            }
            assertThat(responses).extracting(NotificationResponse::id).doesNotHaveDuplicates();
            assertThat(responses).extracting(NotificationResponse::dispatchCount)
                    .containsExactlyInAnyOrderElementsOf(java.util.stream.LongStream.rangeClosed(1, 12).boxed().toList());
        }
        assertThat(notifications.count()).isEqualTo(12);
    }

    @Test
    void concurrentDeliveryFailuresCannotOverrunTheCircuitThreshold() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var futures = java.util.stream.IntStream.range(0, 8).mapToObj(index -> executor.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    service.processNotification("EMAIL", "error-" + index, "");
                    throw new AssertionError("Expected failed delivery or circuit rejection");
                } catch (NotificationException exception) {
                    return exception.reason();
                }
            })).toList();
            start.countDown();
            List<NotificationException.Reason> reasons = new ArrayList<>();
            for (var future : futures) {
                reasons.add(future.get(20, TimeUnit.SECONDS));
            }
            assertThat(reasons).containsExactlyInAnyOrder(DELIVERY_FAILED, DELIVERY_FAILED, DELIVERY_FAILED,
                    CIRCUIT_OPEN, CIRCUIT_OPEN, CIRCUIT_OPEN, CIRCUIT_OPEN, CIRCUIT_OPEN);
        }
        assertThat(notifications.count()).isEqualTo(8);
        assertThat(service.getLatestState().failureCount()).isEqualTo(3);
        assertThat(service.getLatestState().dispatchCount()).isEqualTo(8);
    }

    @Test
    void sendEndpointPreservesTheSuccessfulResponseShape() throws Exception {
        mvc.perform(post(BASE + "/send").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"EMAIL","target":"buyer@example.com","payload":"hello"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(11))
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.type").value("EMAIL"))
                .andExpect(jsonPath("$.target").value("buyer@example.com"))
                .andExpect(jsonPath("$.payload").value("hello"))
                .andExpect(jsonPath("$.status").value("S"))
                .andExpect(jsonPath("$.failureCount").value(0))
                .andExpect(jsonPath("$.dispatchCount").value(1))
                .andExpect(jsonPath("$.blocked").value("N"))
                .andExpect(jsonPath("$.message").value("SENT"))
                .andExpect(jsonPath("$.createdAt").value(NOW.toString()))
                .andExpect(jsonPath("$.updatedAt").value(NOW.toString()));

        mvc.perform(get(BASE + "/history")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].status").value("S"));
        mvc.perform(get(BASE + "/latest")).andExpect(status().isOk())
                .andExpect(jsonPath("$.dispatchCount").value(1));
    }

    @Test
    void emptyReadEndpointsMatchLegacyBehavior() throws Exception {
        mvc.perform(get(BASE + "/history")).andExpect(status().isOk()).andExpect(content().json("[]"));
        mvc.perform(get(BASE + "/latest")).andExpect(status().isOk()).andExpect(content().string(""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"target\":\" \"}",
            "{\"target\":null}",
            "null",
            "{broken"
    })
    void invalidRequestsReturnProblemDetailsWithoutRecordingAttempts(String body) throws Exception {
        mvc.perform(post(BASE + "/send").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").isString())
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
        assertThat(notifications.count()).isZero();
    }

    @Test
    void unsupportedTypeReturns400AndStoresTheOutcome() throws Exception {
        sendRequest("FAX", "buyer@example.com")
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_TYPE"))
                .andExpect(jsonPath("$.detail").value("Unsupported type: FAX"));
        assertThat(service.getLatestState().status()).isEqualTo("U");
    }

    @Test
    void blockedRecipientReturns403WithoutAnAttempt() throws Exception {
        sendRequest("SMS", "BLOCKED@example.com").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("BLOCKED"));
        assertThat(notifications.count()).isZero();
    }

    @Test
    void rateLimitedRecipientReturns429WithoutAnotherAttempt() throws Exception {
        for (int i = 0; i < 3; i++) {
            service.processNotification("SMS", "buyer@example.com", "");
        }
        sendRequest("SMS", "buyer@example.com").andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        assertThat(notifications.count()).isEqualTo(3);
    }

    @Test
    void deliveryFailureReturns502AndOpenCircuitReturns503WithDurableOutcomes() throws Exception {
        for (int i = 0; i < 3; i++) {
            sendRequest("EMAIL", "error@example.com").andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("DELIVERY_FAILED"))
                    .andExpect(jsonPath("$.detail").value("SMTP Timeout"));
        }
        sendRequest("PUSH", "buyer@example.com").andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CIRCUIT_OPEN"));
        assertThat(service.getLatestState().status()).isEqualTo("R");
        assertThat(notifications.count()).isEqualTo(4);
    }

    private org.springframework.test.web.servlet.ResultActions sendRequest(String type, String target) throws Exception {
        return mvc.perform(post(BASE + "/send").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"type":"%s","target":"%s","payload":"hello"}
                        """.formatted(type, target)));
    }

    private void assertFailure(String type, String target, NotificationException.Reason reason) {
        assertThatThrownBy(() -> service.processNotification(type, target, "hello"))
                .isInstanceOfSatisfying(NotificationException.class,
                        exception -> assertThat(exception.reason()).isEqualTo(reason));
    }
}
