package com.example.homework.notification;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import com.example.homework.notification.data.NotificationRepository;
import com.example.homework.notification.data.NotificationTransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static com.example.homework.notification.NotificationType.EMAIL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class NotificationControllerTest {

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

    @BeforeEach
    void resetState() {
        jdbc.update("delete from notification_transaction");
        jdbc.update("delete from notification");
        AtomicLong clockCalls = new AtomicLong();
        when(clock.instant()).thenAnswer(invocation -> NOW.plusSeconds(clockCalls.getAndIncrement()));
    }

    @Test
    void testEndpointsReturnCorrectlyStructuredResponse() throws Exception {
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

        mvc.perform(get(BASE + "/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].status").value("SENT"))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20));

        mvc.perform(get(BASE + "/latest"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notification.type").value("EMAIL"));

        mvc.perform(get(BASE + "/history").param("page", "1").param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isEmpty());
    }

    @Test
    void testReadEndpointsReturnExplicitEmptyResponse() throws Exception {
        mvc.perform(get(BASE + "/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.totalPages").value(0));

        mvc.perform(get(BASE + "/latest"))
                .andExpect(status().isOk())
                .andExpect(content().string(""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"type\":\"FAX\",\"target\":\"buyer\"}",
            "{\"type\":\"\",\"target\":\"buyer\"}",
            "{\"type\":\" \",\"target\":\"buyer\"}",
            "{\"type\":null,\"target\":\"buyer\"}",
            "{\"type\":1,\"target\":\"buyer\"}",
            "{\"type\":\"EMAIL\",\"target\":\" \"}",
            "{\"type\":\"EMAIL\",\"target\":null}",
            "{\"type\":\"EMAIL\",\"target\":\"buyer\"}",
            "{\"type\":\"EMAIL\",\"target\":\"buyer\",\"payload\":null}",
            "null", "{broken"
    })
    void testInvalidRequestsReturn400WithoutPersistence(String body) throws Exception {
        mvc.perform(post(BASE + "/send").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").isString());
        assertThat(notifications.count()).isZero();
        assertThat(notificationTransactions.count()).isZero();
    }

    @Test
    void testOversizedTargetReturns400WithoutPersistence() throws Exception {
        sendRequest("EMAIL", "x".repeat(256))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        assertThat(notifications.count()).isZero();
        assertThat(notificationTransactions.count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"page=-1", "size=0", "size=101", "size=-1", "page=abc", "size=abc"})
    void testInvalidPaginationReturns400(String query) throws Exception {
        mvc.perform(get(BASE + "/history?" + query))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void testInvalidTypesNeverConsumeRecipientQuota() throws Exception {
        for (int i = 0; i < 4; i++) {
            sendRequest("FAX", "buyer").andExpect(status().isBadRequest());
        }
        for (int i = 0; i < 3; i++) {
            sendRequest("SMS", "buyer").andExpect(status().isOk());
        }
        assertThat(notifications.count()).isEqualTo(1);
        assertThat(notificationTransactions.count()).isEqualTo(3);
        mvc.perform(get(BASE + "/history").param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(100));
    }

    @Test
    void testErrorsHaveExpectedHttpStatusesAndDurableOutcomes() throws Exception {
        sendRequest("SMS", "BLOCKED")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("BLOCKED"));

        for (int i = 0; i < 3; i++) {
            sendRequest("EMAIL", "error")
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value("DELIVERY_FAILED"));
            assertThat(service.getLatestState().status()).isEqualTo(NotificationStatus.FAILED);
        }

        sendRequest("EMAIL", "error")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));

        sendRequest("SMS", "error").andExpect(status().isOk());
        assertThat(service.getLatestState().status()).isEqualTo(NotificationStatus.SENT);

        when(clock.instant()).thenReturn(NOW.plusSeconds(120));
        sendRequest("EMAIL", "error")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CIRCUIT_OPEN"));
        assertThat(service.getLatestState().status()).isEqualTo(NotificationStatus.REJECTED);

        assertThat(notificationTransactions.count()).isEqualTo(5);
    }

    private org.springframework.test.web.servlet.ResultActions sendRequest(String type, String target) throws Exception {
        return mvc.perform(post(BASE + "/send").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"type":"%s","target":"%s","payload":"hello"}
                        """.formatted(type, target)));
    }
}
