package com.paymentsaga.orchestrator;

import static com.paymentsaga.orchestrator.PaymentMethod.CARD;
import static com.paymentsaga.orchestrator.PaymentMethod.WALLET;
import static com.paymentsaga.orchestrator.SagaFixtures.account;
import static com.paymentsaga.orchestrator.SagaFixtures.balance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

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
import org.springframework.test.web.servlet.MvcResult;

/** One idempotency key, one order, one run of the saga: sequential retries, against the real services. */
@SpringBootTest(properties = "spring.config.name=orchestrator-service,orchestrator-service-test")
@AutoConfigureMockMvc
class OrderIdempotencyTest {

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
    void aRetryAfterTheOrderCapturedGetsTheIdenticalResponseAndRunsNothing() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 100_000);
        String key = UUID.randomUUID().toString();
        String body = body(500, step("wallet", 200, wallet), step("card", 300, card));

        MvcResult first = place(key, body).andExpect(status().isCreated()).andReturn();
        long eventsAfterFirst = eventCount(key);
        clearInvocations(gateway, lock);

        for (int retry = 0; retry < 3; retry++) {
            MvcResult again = place(key, body).andExpect(status().isCreated()).andReturn();
            assertThat(again.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        }

        verifyNoInteractions(gateway); // no authorize, capture or void
        verify(lock, never()).whileLocked(any(), any()); // and the lock was not even asked for
        assertThat(eventCount(key)).isEqualTo(eventsAfterFirst);
        assertThat(orderCount(key)).isEqualTo(1);
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(99_800);
        assertThat(balance(jdbc, CARD, card)).isEqualTo(99_700);
    }

    @Test
    void aRetryAfterTheOrderWasCompensatedGetsTheIdenticalCompensatedResponse() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 10); // declines
        String key = UUID.randomUUID().toString();
        String body = body(500, step("wallet", 200, wallet), step("card", 300, card));

        MvcResult first = place(key, body).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated")).andReturn();
        clearInvocations(gateway, lock);

        MvcResult again = place(key, body).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(2))
                .andExpect(jsonPath("$.failure_reason").value("declined"))
                .andReturn();

        assertThat(again.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        verifyNoInteractions(gateway);
        verify(lock, never()).whileLocked(any(), any());
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(100_000);
    }

    @Test
    void theSameRequestReSerializedIsTheSameRequest() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String key = UUID.randomUUID().toString();
        MvcResult first = place(key, "{\"total_amount\":300,\"currency\":\"inr\",\"steps\":["
                + "{\"payment_method\":\"wallet\",\"amount\":300,\"account_id\":\"" + wallet + "\"}]}")
                .andExpect(status().isCreated()).andReturn();

        // Keys in another order, whitespace added.
        MvcResult again = place(key, "{ \"steps\": [ { \"account_id\": \"" + wallet
                + "\", \"amount\": 300, \"payment_method\": \"wallet\" } ], \"currency\": \"inr\", \"total_amount\": 300 }")
                .andExpect(status().isCreated()).andReturn();

        assertThat(again.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(9_700);
    }

    @Test
    void theSameKeyWithADifferentBodyIsRefusedAndChangesNothing() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String otherWallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 100_000);
        String key = UUID.randomUUID().toString();
        place(key, body(500, step("wallet", 200, wallet), step("card", 300, card))).andExpect(status().isCreated());
        clearInvocations(gateway, lock);

        for (String different : new String[] {
                body(500, step("wallet", 100, wallet), step("card", 400, card)),            // another split
                body(500, step("wallet", 200, otherWallet), step("card", 300, card)),       // another account
                body(500, step("card", 300, card), step("wallet", 200, wallet)),            // another order of steps
                body(700, step("wallet", 400, wallet), step("card", 300, card)),            // another total
                body(500, step("wallet", 200, wallet), step("card", 300, card)).replace("\"inr\"", "\"usd\"")}) {
            place(key, different).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.error").value("idempotency_key_reused_with_different_params"));
        }

        verifyNoInteractions(gateway);
        assertThat(orderCount(key)).isEqualTo(1);
        assertThat(balance(jdbc, WALLET, otherWallet)).isEqualTo(100_000);
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(99_800);
    }

    @Test
    void aDuplicateWhileAnotherRunHoldsTheLockIsTurnedAwayAndTheOrderIsLaterCompletedByARetry() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String key = UUID.randomUUID().toString();
        String body = body(200, step("wallet", 200, wallet));
        // A run that owns the lock the moment this request goes for it.
        org.mockito.Mockito.doAnswer(invocation -> {
            redis.opsForValue().set(OrderLock.redisKey(invocation.getArgument(0)), "another-run");
            return invocation.callRealMethod();
        }).when(lock).whileLocked(any(), any());

        place(key, body).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("request_in_progress"));
        // The duplicate finds the order already there, and is turned away just the same.
        place(key, body).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("request_in_progress"));

        UUID orderId = orderId(key);
        assertThat(orderCount(key)).isEqualTo(1);
        verifyNoInteractions(gateway);
        assertThat(orderStatus(orderId)).isEqualTo("INITIATED");

        // The other run goes away; a retry finds an order that never started and runs it.
        redis.delete(OrderLock.redisKey(orderId));
        org.mockito.Mockito.reset(lock);
        place(key, body).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("captured"));
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(9_800);
        assertThat(orderCount(key)).isEqualTo(1);
    }

    @Test
    void anOrderStuckMidwayIsReportedAsStuckNotRunAgainAndNotMistakenForFinished() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String body;
        // [status the order was left in, error the retry is told]
        String[][] stuck = {
                {"COMPENSATING", "compensation_incomplete"}, {"FAILED", "compensation_incomplete"},
                {"CAPTURING", "capture_incomplete"}, {"AUTHORIZED", "capture_incomplete"}};
        for (String[] state : stuck) {
            String key = UUID.randomUUID().toString();
            body = body(200, step("wallet", 200, wallet));
            place(key, body).andExpect(status().isCreated());
            jdbc.sql("UPDATE orders SET status = :s WHERE idempotency_key = :k").param("s", state[0]).param("k", key).update();
            clearInvocations(gateway);

            place(key, body).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error").value(state[1]))
                    .andExpect(jsonPath("$.order_id").value("ord_" + orderId(key)));

            verifyNoInteractions(gateway);
            assertThat(orderStatus(orderId(key))).isEqualTo(state[0]);
        }
        // Held by a live run, though, the same order is simply "in progress".
        String key = UUID.randomUUID().toString();
        body = body(200, step("wallet", 200, wallet));
        place(key, body).andExpect(status().isCreated());
        jdbc.sql("UPDATE orders SET status = 'COMPENSATING' WHERE idempotency_key = :k").param("k", key).update();
        redis.opsForValue().set(OrderLock.redisKey(orderId(key)), "live-run");
        place(key, body).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("request_in_progress"));
        redis.delete(OrderLock.redisKey(orderId(key)));
    }

    @Test
    void anInvalidRequestIsRefusedBeforeTheKeyIsLookedUp() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String key = UUID.randomUUID().toString();
        place(key, body(200, step("wallet", 200, wallet))).andExpect(status().isCreated());

        place(key, "{\"total_amount\":1,\"currency\":\"inr\",\"steps\":[]}").andExpect(status().isBadRequest());
        place(key, "not json").andExpect(status().isBadRequest());
    }

    // ---- overlapping runs (what the lock normally prevents)

    @Test
    void duplicateOrderFailedEventsNeverBreakTheCachedResultAndTheFirstOneWins() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 10); // declines
        String key = UUID.randomUUID().toString();
        String body = body(500, step("wallet", 200, wallet), step("card", 300, card));
        MvcResult first = place(key, body).andExpect(status().isOk())
                .andExpect(jsonPath("$.failed_step").value(2)).andReturn();
        UUID orderId = orderId(key);

        // Overlapping runs that each failed the order leave several ORDER_FAILED events, not always agreeing.
        for (String payload : new String[] {
                "{\"status\":\"FAILED\",\"failed_step\":1,\"reason\":\"unavailable\"}",
                "{\"status\":\"FAILED\",\"failed_step\":2,\"reason\":\"rejected\"}"}) {
            jdbc.sql("INSERT INTO saga_events (order_id, event_type, payload) VALUES (:id, 'ORDER_FAILED', CAST(:p AS jsonb))")
                    .param("id", orderId).param("p", payload).update();
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM saga_events WHERE order_id = :id AND event_type = 'ORDER_FAILED'")
                .param("id", orderId).query(Long.class).single()).isEqualTo(3);

        // The earliest is the cause, and unlike the latest it cannot change as more duplicates arrive.
        for (int retry = 0; retry < 3; retry++) {
            MvcResult again = place(key, body).andExpect(status().isOk()).andReturn();
            assertThat(again.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        }
    }

    @Test
    void aStepAnotherRunAlreadyCapturedIsAdoptedNotMistakenForADeclineAndNotCompensated() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 100_000);
        String key = UUID.randomUUID().toString();
        String body = body(500, step("wallet", 200, wallet), step("card", 300, card));
        place(key, body).andExpect(status().isCreated());
        UUID orderId = orderId(key);
        // A slower run's view: it started before the other run got anywhere, so the order and its steps look
        // unstarted to it, while the services have long since captured both holds.
        rewindToAuthorizing(orderId);
        clearInvocations(gateway);

        place(key, body).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("captured"));

        assertThat(orderStatus(orderId)).isEqualTo("CAPTURED");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM saga_events WHERE order_id = :id AND event_type IN ('ORDER_FAILED', 'STEP_FAILED')")
                .param("id", orderId).query(Long.class).single()).isZero();
        verify(gateway, never()).voidAuthorization(any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        // It saw the captured authorizations and said so, once per step.
        assertThat(jdbc.sql("SELECT payload ->> 'observed_status' FROM saga_events WHERE order_id = :id AND jsonb_exists(payload, 'observed_status') ORDER BY created_at")
                .param("id", orderId).query(String.class).list()).containsExactly("CAPTURED", "CAPTURED");
        // The money is where the first run left it.
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(99_800);
        assertThat(balance(jdbc, CARD, card)).isEqualTo(99_700);
    }

    @Test
    void aStepAnotherRunAlreadyVoidedMakesThisRunStandDownWithoutStartingCompensation() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 10); // declines, so the first run compensates
        String key = UUID.randomUUID().toString();
        String body = body(500, step("wallet", 200, wallet), step("card", 300, card));
        place(key, body).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("compensated"));
        UUID orderId = orderId(key);
        rewindToAuthorizing(orderId);
        clearInvocations(gateway);

        place(key, body).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("request_in_progress"));

        // It did not fail the order a second time, did not void anything, and recorded that it stood down.
        assertThat(orderStatus(orderId)).isEqualTo("AUTHORIZING");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM saga_events WHERE order_id = :id AND event_type = 'ORDER_FAILED'")
                .param("id", orderId).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM saga_events WHERE order_id = :id AND event_type = 'CONCURRENT_RUN_DETECTED'")
                .param("id", orderId).query(Long.class).single()).isEqualTo(1);
        verify(gateway, never()).voidAuthorization(any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        verify(gateway, never()).capture(any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        assertThat(redis.hasKey(OrderLock.redisKey(orderId))).isFalse(); // and released the lock
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(100_000);
    }

    /** Puts an order back as a run that began before any other made progress would see it. */
    private void rewindToAuthorizing(UUID orderId) {
        jdbc.sql("UPDATE orders SET status = 'AUTHORIZING' WHERE id = :id").param("id", orderId).update();
        jdbc.sql("UPDATE order_payment_steps SET status = 'PENDING', external_authorization_id = NULL WHERE order_id = :id")
                .param("id", orderId).update();
    }

    // ---- helpers

    private static String step(String method, long amount, String account) {
        return "{\"payment_method\":\"%s\",\"amount\":%d,\"account_id\":\"%s\"}".formatted(method, amount, account);
    }

    private static String body(long total, String... steps) {
        return "{\"total_amount\":%d,\"currency\":\"inr\",\"steps\":[%s]}".formatted(total, String.join(",", steps));
    }

    private org.springframework.test.web.servlet.ResultActions place(String key, String body) throws Exception {
        return mvc.perform(post("/v1/orders").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private UUID orderId(String key) {
        return jdbc.sql("SELECT id FROM orders WHERE idempotency_key = :key").param("key", key).query(UUID.class).single();
    }

    private String orderStatus(UUID id) {
        return jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", id).query(String.class).single();
    }

    private long orderCount(String key) {
        return jdbc.sql("SELECT COUNT(*) FROM orders WHERE idempotency_key = :key").param("key", key).query(Long.class).single();
    }

    private long eventCount(String key) {
        return jdbc.sql("SELECT COUNT(*) FROM saga_events WHERE order_id = (SELECT id FROM orders WHERE idempotency_key = :key)")
                .param("key", key).query(Long.class).single();
    }
}
