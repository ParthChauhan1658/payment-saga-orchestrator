package com.paymentsaga.orchestrator;

import static com.paymentsaga.orchestrator.PaymentMethod.CARD;
import static com.paymentsaga.orchestrator.PaymentMethod.WALLET;
import static com.paymentsaga.orchestrator.SagaFixtures.account;
import static com.paymentsaga.orchestrator.SagaFixtures.authorizations;
import static com.paymentsaga.orchestrator.SagaFixtures.balance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentsaga.orchestrator.FaultyProxy.Fault;

/**
 * Failure at a step, mid-chain, against the real services. The card service sits behind a
 * {@link FaultyProxy} so that failures can be injected at exactly one call; the wallet service is
 * always genuine. Every claim about money is checked in the services' own tables.
 */
@SpringBootTest(properties = "spring.config.name=orchestrator-service,orchestrator-service-test")
@AutoConfigureMockMvc
class CompensationSagaTest {

    static FaultyProxy cardProxy;

    @BeforeAll
    static void startProxy() throws Exception {
        cardProxy = new FaultyProxy(SagaServices.get().cardUrl);
    }

    @AfterAll
    static void stopProxy() {
        cardProxy.close();
    }

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        registry.add("saga.services.wallet.url", () -> SagaServices.get().walletUrl);
        registry.add("saga.services.card.url", () -> cardProxy.url());
        // Short, so that the HANG fault is a timeout within the test's patience.
        registry.add("saga.services.card.read-timeout", () -> "1s");
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectMapper json;

    @MockitoSpyBean
    HttpPaymentMethodGateway gateway;

    @BeforeEach
    void resetProxy() {
        cardProxy.reset();
    }

    // ---- a declined step: an answer, not a failure

    @Test
    void aDeclinedStepMidChainVoidsTheEarlierStepAndReportsCompensated() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 10_000); // cannot cover 30_000
        String key = UUID.randomUUID().toString();

        JsonNode response = json.readTree(place(key, 50_000, step("wallet", 20_000, wallet), step("card", 30_000, card))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(2))
                .andExpect(jsonPath("$.failure_reason").value("declined"))
                .andExpect(jsonPath("$.steps[0].status").value("voided"))
                .andExpect(jsonPath("$.steps[1].status").value("failed"))
                .andExpect(jsonPath("$.steps[1].authorization_id").doesNotExist()) // a failed step has none
                .andReturn().getResponse().getContentAsString());
        UUID orderId = UUID.fromString(response.get("order_id").asText().substring("ord_".length()));

        assertThat(orderStatus(orderId)).isEqualTo("COMPENSATED");
        assertThat(stepStatuses(orderId)).containsExactly("1 VOIDED", "2 FAILED");
        assertThat(events(orderId)).containsExactly("ORDER_CREATED", "STEP_AUTHORIZED", "STEP_FAILED", "ORDER_FAILED",
                "ORDER_COMPENSATING", "STEP_VOIDED", "ORDER_COMPENSATED");

        // The money, in the services' own tables: the hold is released, not merely marked.
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(100_000);
        assertThat(authorizations(jdbc, WALLET, orderId + ":")).isEqualTo(Map.of(orderId + ":1", "VOIDED"));
        assertThat(balance(jdbc, CARD, card)).isEqualTo(10_000);
        assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "FAILED"));
        // Nothing was ever captured.
        verify(gateway, never()).capture(any(), anyString(), anyString());
    }

    @Test
    void aDeclineAtTheVeryFirstStepHasNothingToVoid() throws Exception {
        String wallet = account(jdbc, WALLET, 100);
        String card = account(jdbc, CARD, 1_000);

        JsonNode response = place(UUID.randomUUID().toString(), 600, step("wallet", 300, wallet), step("card", 300, card))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(1))
                .andExpect(jsonPath("$.steps[0].status").value("failed"))
                .andExpect(jsonPath("$.steps[1].status").value("pending"))
                .andReturn().getResponse().getContentAsString().transform(this::tree);

        // Step 2 was never attempted, so the card service never heard of this order.
        assertThat(authorizations(jdbc, CARD, response.get("order_id").asText().substring(4) + ":")).isEmpty();
        verify(gateway, never()).voidAuthorization(any(), anyString(), anyString());
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(100);
        assertThat(balance(jdbc, CARD, card)).isEqualTo(1_000);
    }

    @Test
    void aStepThatFailsLastVoidsEveryEarlierStepInReverseOrderAndNothingWasEverCaptured() throws Exception {
        String walletA = account(jdbc, WALLET, 5_000);
        String cardB = account(jdbc, CARD, 5_000);
        String walletC = account(jdbc, WALLET, 50); // step 3 cannot be covered
        String key = UUID.randomUUID().toString();
        List<Map<String, String>> heldAtEachVoid = new ArrayList<>();
        doAnswer(invocation -> {
            String stepKey = invocation.getArgument(1);
            String prefix = stepKey.substring(0, stepKey.indexOf(':') + 1);
            Map<String, String> held = new java.util.TreeMap<>(authorizations(jdbc, WALLET, prefix));
            held.putAll(authorizations(jdbc, CARD, prefix));
            heldAtEachVoid.add(held);
            return invocation.callRealMethod();
        }).when(gateway).voidAuthorization(any(), anyString(), anyString());

        place(key, 3_000, step("wallet", 1_000, walletA), step("card", 1_500, cardB), step("wallet", 500, walletC))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(3));

        UUID orderId = orderId(key);
        InOrder calls = inOrder(gateway);
        calls.verify(gateway).voidAuthorization(eq(CARD), eq(orderId + ":2:void"), anyString());
        calls.verify(gateway).voidAuthorization(eq(WALLET), eq(orderId + ":1:void"), anyString());
        verify(gateway, never()).capture(any(), anyString(), anyString());

        // Right up to the first void, both earlier steps were merely AUTHORIZED, never CAPTURED.
        assertThat(heldAtEachVoid.get(0)).containsOnly(
                Map.entry(orderId + ":1", "AUTHORIZED"), Map.entry(orderId + ":2", "AUTHORIZED"), Map.entry(orderId + ":3", "FAILED"));
        assertThat(heldAtEachVoid.get(1)).containsOnly(
                Map.entry(orderId + ":1", "AUTHORIZED"), Map.entry(orderId + ":2", "VOIDED"), Map.entry(orderId + ":3", "FAILED"));
        assertThat(stepStatuses(orderId)).containsExactly("1 VOIDED", "2 VOIDED", "3 FAILED");
        assertThat(balance(jdbc, WALLET, walletA)).isEqualTo(5_000);
        assertThat(balance(jdbc, CARD, cardB)).isEqualTo(5_000);
        assertThat(balance(jdbc, WALLET, walletC)).isEqualTo(50);
        assertThat(events(orderId)).containsExactly("ORDER_CREATED", "STEP_AUTHORIZED", "STEP_AUTHORIZED", "STEP_FAILED",
                "ORDER_FAILED", "ORDER_COMPENSATING", "STEP_VOIDED", "STEP_VOIDED", "ORDER_COMPENSATED");
    }

    @Test
    void aRejectedRequestIsDefinitiveSoItIsNotRetriedButStillCompensates() throws Exception {
        String wallet = account(jdbc, WALLET, 1_000);
        String key = UUID.randomUUID().toString();

        // The card service answers 404: no such account.
        place(key, 500, step("wallet", 200, wallet), step("card", 300, "acc_" + UUID.randomUUID()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(2))
                .andExpect(jsonPath("$.failure_reason").value("rejected"));

        assertThat(cardProxy.requests("/v1/authorize")).hasSize(1);
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(1_000);
    }

    // ---- transport failure: retried once, then compensated

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"DROP_BEFORE", "DROP_AFTER", "ERROR_503", "HANG"})
    void anUnreachableStepIsRetriedOnceThenTheOrderIsCompensated(Fault fault) throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 100_000);
        String key = UUID.randomUUID().toString();
        cardProxy.failAlways("/v1/authorize", fault);

        place(key, 50_000, step("wallet", 20_000, wallet), step("card", 30_000, card))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(2))
                .andExpect(jsonPath("$.failure_reason").value("unavailable"))
                .andExpect(jsonPath("$.steps[0].status").value("voided"));

        UUID orderId = orderId(key);
        // One try and one retry, both with the spec's key: the retry is the same request again.
        assertThat(cardProxy.requests("/v1/authorize")).hasSize(2);
        assertThat(cardProxy.requests("/v1/authorize")).allSatisfy(body -> assertThat(body).contains("\"" + orderId + ":2\""));
        assertThat(cardProxy.requests("/v1/authorize").get(0)).isEqualTo(cardProxy.requests("/v1/authorize").get(1));
        // Then, with no answer in hand, the saga asked the card service what became of that key.
        assertThat(cardProxy.requests("/v1/authorizations/by-key/" + orderId + ":2")).hasSize(1);

        assertThat(orderStatus(orderId)).isEqualTo("COMPENSATED");
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(100_000);
        assertThat(authorizations(jdbc, WALLET, orderId + ":")).isEqualTo(Map.of(orderId + ":1", "VOIDED"));
        verify(gateway, never()).capture(any(), anyString(), anyString());
        JsonNode failed = stepFailedEvent(orderId);
        assertThat(failed.get("outcome_unknown").asBoolean()).isFalse(); // always resolved now

        if (fault == Fault.DROP_AFTER) {
            // The card service did apply the request whose reply was lost. The saga found that hold and voided it.
            assertThat(failed.get("resolution").asText()).isEqualTo("hold_found");
            assertThat(stepStatuses(orderId)).containsExactly("1 VOIDED", "2 VOIDED");
            assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "VOIDED"));
        } else {
            // The card service never saw it (or never finished it): there was no hold to find.
            assertThat(failed.get("resolution").asText()).isEqualTo("not_applied");
            assertThat(stepStatuses(orderId)).containsExactly("1 VOIDED", "2 FAILED");
            assertThat(authorizations(jdbc, CARD, orderId + ":")).isEmpty();
        }
        assertThat(balance(jdbc, CARD, card)).isEqualTo(100_000);
    }

    /** The case this exists for: both attempts fail by transport, yet the second one was applied. */
    @Test
    void anAuthorizeAppliedOnlyOnTheRetryWhoseReplyIsLostIsFoundAndVoidedNotLeftStuck() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 100_000);
        String key = UUID.randomUUID().toString();
        // Attempt 1 never reaches the service; attempt 2 does, is applied, and its reply is lost.
        cardProxy.failInSequence("/v1/authorize", Fault.DROP_BEFORE, Fault.DROP_AFTER);

        place(key, 50_000, step("wallet", 20_000, wallet), step("card", 30_000, card))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(2))
                .andExpect(jsonPath("$.steps[0].status").value("voided"))
                .andExpect(jsonPath("$.steps[1].status").value("voided"));

        UUID orderId = orderId(key);
        assertThat(cardProxy.requests("/v1/authorize")).hasSize(2);
        assertThat(cardProxy.requests("/v1/authorizations/by-key/")).hasSize(1);

        // The hold the saga never got an id for is released, in the service's own table and balance.
        assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "VOIDED"));
        assertThat(balance(jdbc, CARD, card)).isEqualTo(100_000);
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(100_000);
        assertThat(orderStatus(orderId)).isEqualTo("COMPENSATED");

        JsonNode failed = stepFailedEvent(orderId);
        assertThat(failed.get("outcome_unknown").asBoolean()).isFalse();
        assertThat(failed.get("resolution").asText()).isEqualTo("hold_found");
        assertThat(failed.get("authorization_id").asText()).startsWith("auth_");
        // The recovered hold is voided first, because it is the later step.
        assertThat(events(orderId)).containsExactly("ORDER_CREATED", "STEP_AUTHORIZED", "STEP_FAILED", "ORDER_FAILED",
                "ORDER_COMPENSATING", "STEP_VOIDED", "STEP_VOIDED", "ORDER_COMPENSATED");
        InOrder calls = inOrder(gateway);
        calls.verify(gateway).voidAuthorization(eq(CARD), eq(orderId + ":2:void"), eq(failed.get("authorization_id").asText()));
        calls.verify(gateway).voidAuthorization(eq(WALLET), eq(orderId + ":1:void"), anyString());
    }

    @Test
    void ifTheLookupFailsToo_theOutcomeIsGenuinelyUnknownAndThatIsRecorded() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 100_000);
        String key = UUID.randomUUID().toString();
        cardProxy.failAlways("/v1/authorize", Fault.DROP_AFTER);          // applied, never answered
        cardProxy.failAlways("/v1/authorizations/by-key", Fault.ERROR_503); // and cannot be asked either

        place(key, 50_000, step("wallet", 20_000, wallet), step("card", 30_000, card))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(2));

        UUID orderId = orderId(key);
        assertThat(cardProxy.requests("/v1/authorizations/by-key/")).hasSize(2); // asked, retried, gave up
        JsonNode failed = stepFailedEvent(orderId);
        assertThat(failed.get("outcome_unknown").asBoolean()).isTrue();
        assertThat(failed.has("resolution")).isFalse();
        // The wallet step is still compensated. The card hold is the one thing left, and the event says so.
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(100_000);
        assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "AUTHORIZED"));
        assertThat(balance(jdbc, CARD, card)).isEqualTo(70_000);
    }

    @Test
    void aDeclineWhoseReplyWasLostIsRecognisedAsADeclineByTheLookup() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 100); // cannot cover 30_000
        String key = UUID.randomUUID().toString();
        cardProxy.failAlways("/v1/authorize", Fault.DROP_AFTER);

        place(key, 50_000, step("wallet", 20_000, wallet), step("card", 30_000, card))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(2))
                .andExpect(jsonPath("$.failure_reason").value("declined"))
                .andExpect(jsonPath("$.steps[1].status").value("failed"));

        UUID orderId = orderId(key);
        JsonNode failed = stepFailedEvent(orderId);
        assertThat(failed.get("outcome_unknown").asBoolean()).isFalse();
        assertThat(failed.get("resolution").asText()).isEqualTo("declined");
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(100_000);
        assertThat(balance(jdbc, CARD, card)).isEqualTo(100);
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"DROP_BEFORE", "DROP_AFTER", "ERROR_503", "HANG"})
    void aSingleTransportFailureIsAbsorbedByTheRetryAndTheOrderCaptures(Fault fault) throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 100_000);
        String key = UUID.randomUUID().toString();
        cardProxy.fail("/v1/authorize", fault, 1);

        place(key, 50_000, step("wallet", 20_000, wallet), step("card", 30_000, card))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("captured"));

        UUID orderId = orderId(key);
        assertThat(cardProxy.requests("/v1/authorize")).hasSize(2);
        // Even when the first attempt really was applied (DROP_AFTER), the retry found it: one hold, debited once.
        assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "CAPTURED"));
        assertThat(balance(jdbc, CARD, card)).isEqualTo(70_000);
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(80_000);
    }

    // ---- compensation itself failing

    @Test
    void aVoidThatCannotBeCompletedIsAnOperationalErrorRecordedAsAnEventAndTheOtherHoldsAreStillReleased() throws Exception {
        String walletA = account(jdbc, WALLET, 5_000);
        String cardB = account(jdbc, CARD, 5_000);
        String walletC = account(jdbc, WALLET, 50); // step 3 declines, which starts compensation
        String key = UUID.randomUUID().toString();
        cardProxy.failAlways("/v1/void", Fault.ERROR_503);

        mvcPlace(key, 3_000, step("wallet", 1_000, walletA), step("card", 1_500, cardB), step("wallet", 500, walletC))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("compensation_incomplete"))
                .andExpect(jsonPath("$.status").value("compensating"))
                .andExpect(jsonPath("$.order_id").value("ord_" + orderId(key)));

        UUID orderId = orderId(key);
        assertThat(cardProxy.requests("/v1/void")).hasSize(2); // tried, retried, gave up
        // The order is stuck in COMPENSATING with the card hold still in place...
        assertThat(orderStatus(orderId)).isEqualTo("COMPENSATING");
        assertThat(stepStatuses(orderId)).containsExactly("1 VOIDED", "2 AUTHORIZED", "3 FAILED");
        assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "AUTHORIZED"));
        assertThat(balance(jdbc, CARD, cardB)).isEqualTo(3_500);
        // ...but the failure did not stop the wallet hold below it from being released.
        assertThat(balance(jdbc, WALLET, walletA)).isEqualTo(5_000);
        // And the problem is on record even though the client only saw an error.
        assertThat(events(orderId)).containsExactly("ORDER_CREATED", "STEP_AUTHORIZED", "STEP_AUTHORIZED", "STEP_FAILED",
                "ORDER_FAILED", "ORDER_COMPENSATING", "STEP_VOID_FAILED", "STEP_VOIDED", "COMPENSATION_FAILED");
        verify(gateway, never()).capture(any(), anyString(), anyString());
    }

    @Test
    void aLostVoidReplyIsRetriedSafelyAndTheHoldIsReleasedExactlyOnce() throws Exception {
        String wallet = account(jdbc, WALLET, 5_000);
        String card = account(jdbc, CARD, 5_000);
        String walletC = account(jdbc, WALLET, 50);
        String key = UUID.randomUUID().toString();
        cardProxy.fail("/v1/void", Fault.DROP_AFTER, 1);

        place(key, 2_500, step("wallet", 1_000, wallet), step("card", 1_000, card), step("wallet", 500, walletC))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"));

        assertThat(cardProxy.requests("/v1/void")).hasSize(2);
        assertThat(balance(jdbc, CARD, card)).isEqualTo(5_000); // not 6_000: the retry did not refund twice
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(5_000);
    }

    // ---- a capture failing after everything authorized

    @Test
    void aCaptureThatCannotBeCompletedLeavesTheOrderCapturingAndIsNotVoided() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String card = account(jdbc, CARD, 10_000);
        String key = UUID.randomUUID().toString();
        cardProxy.failAlways("/v1/capture", Fault.ERROR_503);

        mvcPlace(key, 500, step("wallet", 200, wallet), step("card", 300, card))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("capture_incomplete"))
                .andExpect(jsonPath("$.status").value("capturing"));

        UUID orderId = orderId(key);
        assertThat(cardProxy.requests("/v1/capture")).hasSize(2);
        assertThat(orderStatus(orderId)).isEqualTo("CAPTURING");
        // Step 1 is settled and cannot be undone; step 2 stays held for a later capture.
        assertThat(stepStatuses(orderId)).containsExactly("1 CAPTURED", "2 AUTHORIZED");
        assertThat(authorizations(jdbc, WALLET, orderId + ":")).isEqualTo(Map.of(orderId + ":1", "CAPTURED"));
        assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "AUTHORIZED"));
        assertThat(events(orderId)).endsWith("STEP_CAPTURED", "CAPTURE_FAILED");
        verify(gateway, never()).voidAuthorization(any(), anyString(), anyString());
    }

    @Test
    void aLostCaptureReplyIsRetriedSafelyAndTheOrderCaptures() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String card = account(jdbc, CARD, 10_000);
        cardProxy.fail("/v1/capture", Fault.DROP_AFTER, 1);

        place(UUID.randomUUID().toString(), 500, step("wallet", 200, wallet), step("card", 300, card))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("captured"));

        assertThat(cardProxy.requests("/v1/capture")).hasSize(2);
        assertThat(balance(jdbc, CARD, card)).isEqualTo(9_700);
    }

    // ---- helpers

    private static String step(String method, long amount, String account) {
        return "{\"payment_method\":\"%s\",\"amount\":%d,\"account_id\":\"%s\"}".formatted(method, amount, account);
    }

    private ResultActions place(String key, long total, String... steps) throws Exception {
        return mvcPlace(key, total, steps);
    }

    private ResultActions mvcPlace(String key, long total, String... steps) throws Exception {
        return mvc.perform(post("/v1/orders").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"total_amount\":%d,\"currency\":\"inr\",\"steps\":[%s]}".formatted(total, String.join(",", steps))));
    }

    private JsonNode tree(String body) {
        try {
            return json.readTree(body);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private UUID orderId(String key) {
        return jdbc.sql("SELECT id FROM orders WHERE idempotency_key = :key").param("key", key).query(UUID.class).single();
    }

    private String orderStatus(UUID orderId) {
        return jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", orderId).query(String.class).single();
    }

    private List<String> stepStatuses(UUID orderId) {
        return jdbc.sql("SELECT sequence || ' ' || status FROM order_payment_steps WHERE order_id = :id ORDER BY sequence")
                .param("id", orderId).query(String.class).list();
    }

    private JsonNode stepFailedEvent(UUID orderId) throws Exception {
        return json.readTree(jdbc.sql("SELECT payload::text FROM saga_events WHERE order_id = :id AND event_type = 'STEP_FAILED'")
                .param("id", orderId).query(String.class).single());
    }

    private List<String> events(UUID orderId) {
        return jdbc.sql("SELECT event_type FROM saga_events WHERE order_id = :id ORDER BY created_at, id")
                .param("id", orderId).query(String.class).list();
    }
}
