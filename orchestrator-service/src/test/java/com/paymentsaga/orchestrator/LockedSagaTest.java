package com.paymentsaga.orchestrator;

import static com.paymentsaga.orchestrator.PaymentMethod.CARD;
import static com.paymentsaga.orchestrator.PaymentMethod.WALLET;
import static com.paymentsaga.orchestrator.SagaFixtures.account;
import static com.paymentsaga.orchestrator.SagaFixtures.balance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** The lock around the saga, against the real services and real Redis. */
@SpringBootTest(properties = "spring.config.name=orchestrator-service,orchestrator-service-test")
@AutoConfigureMockMvc
class LockedSagaTest {

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        SagaServices services = SagaServices.get();
        registry.add("saga.services.wallet.url", () -> services.walletUrl);
        registry.add("saga.services.card.url", () -> services.cardUrl);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    StringRedisTemplate redis;

    @MockitoSpyBean
    HttpPaymentMethodGateway gateway;

    @MockitoSpyBean
    OrderLock lock;

    @Test
    void theLockIsHeldForTheWholeSagaAndReleasedAfterwards() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String card = account(jdbc, CARD, 10_000);
        String key = UUID.randomUUID().toString();
        List<Long> ttlsSeenAtEachCall = new ArrayList<>();
        // Look at Redis at every downstream call, then let the call through.
        doAnswer(invocation -> {
            String stepKey = invocation.getArgument(1);
            ttlsSeenAtEachCall.add(redis.getExpire(OrderLock.redisKey(UUID.fromString(stepKey.substring(0, 36))), TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(gateway).authorize(any(), anyString(), anyString(), anyLong());
        doAnswer(invocation -> {
            String stepKey = invocation.getArgument(1);
            ttlsSeenAtEachCall.add(redis.getExpire(OrderLock.redisKey(UUID.fromString(stepKey.substring(0, 36))), TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(gateway).capture(any(), anyString(), anyString());

        place(key, 500, step("wallet", 200, wallet), step("card", 300, card)).andExpect(status().isCreated());

        assertThat(ttlsSeenAtEachCall).hasSize(4).allSatisfy(ttl -> assertThat(ttl).isBetween(1L, 60L));
        assertThat(redis.hasKey(OrderLock.redisKey(orderId(key)))).isFalse();
    }

    @Test
    void aRunThatFindsTheOrderLockedIsTurnedAwayWithoutTouchingAnyService() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String key = UUID.randomUUID().toString();
        // The moment this run goes for its order's lock, another run is found to hold it.
        doAnswer(invocation -> {
            redis.opsForValue().set(OrderLock.redisKey(invocation.getArgument(0)), "another-run");
            return invocation.callRealMethod();
        }).when(lock).whileLocked(any(), any());

        place(key, 200, step("wallet", 200, wallet))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("request_in_progress"));

        UUID orderId = orderId(key);
        verifyNoInteractions(gateway);
        assertThat(jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", orderId).query(String.class).single())
                .isEqualTo("INITIATED");
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(10_000);
        // The turned-away run did not release the other one's lock.
        assertThat(redis.opsForValue().get(OrderLock.redisKey(orderId))).isEqualTo("another-run");
        redis.delete(OrderLock.redisKey(orderId));
    }

    @Test
    void theLockIsReleasedAfterACompensatedOrder() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String card = account(jdbc, CARD, 10); // declines
        String key = UUID.randomUUID().toString();

        place(key, 500, step("wallet", 200, wallet), step("card", 300, card))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"));

        assertThat(redis.hasKey(OrderLock.redisKey(orderId(key)))).isFalse();
    }

    @Test
    void theLockIsReleasedEvenWhenTheSagaEndsInAnError() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String key = UUID.randomUUID().toString();
        // A capture that cannot complete ends the request with a 503.
        doAnswer(invocation -> {
            throw new TransportException("capture down", null);
        }).when(gateway).capture(any(), anyString(), anyString());

        place(key, 200, step("wallet", 200, wallet)).andExpect(status().isServiceUnavailable());

        assertThat(redis.hasKey(OrderLock.redisKey(orderId(key)))).isFalse();
    }

    private static String step(String method, long amount, String account) {
        return "{\"payment_method\":\"%s\",\"amount\":%d,\"account_id\":\"%s\"}".formatted(method, amount, account);
    }

    private ResultActions place(String key, long total, String... steps) throws Exception {
        return mvc.perform(post("/v1/orders").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"total_amount\":%d,\"currency\":\"inr\",\"steps\":[%s]}".formatted(total, String.join(",", steps))));
    }

    private UUID orderId(String key) {
        return jdbc.sql("SELECT id FROM orders WHERE idempotency_key = :key").param("key", key).query(UUID.class).single();
    }
}
