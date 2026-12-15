package com.paymentsaga.orchestrator;

import static com.paymentsaga.orchestrator.SagaFixtures.account;
import static com.paymentsaga.orchestrator.SagaFixtures.authorizations;
import static com.paymentsaga.orchestrator.SagaFixtures.balance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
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

import static com.paymentsaga.orchestrator.PaymentMethod.CARD;
import static com.paymentsaga.orchestrator.PaymentMethod.WALLET;

/**
 * The chain end to end: the orchestrator against the real wallet and card services, over HTTP, on a
 * real Postgres. Every claim about money is checked in the services' own tables.
 */
@SpringBootTest(properties = "spring.config.name=orchestrator-service,orchestrator-service-test")
@AutoConfigureMockMvc
class HappyPathSagaTest {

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
    ObjectMapper json;

    @MockitoSpyBean
    HttpPaymentMethodGateway gateway;

    @Test
    void walletThenCardAuthorizeThenCaptureAndEveryBalanceReflectsIt() throws Exception {
        String wallet = account(jdbc, WALLET, 100_000);
        String card = account(jdbc, CARD, 100_000);
        String key = UUID.randomUUID().toString();

        JsonNode response = json.readTree(place(key, 50_000, step("wallet", 20_000, wallet), step("card", 30_000, card))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("captured"))
                .andExpect(jsonPath("$.total_amount").value(50_000))
                .andExpect(jsonPath("$.currency").value("inr"))
                .andExpect(jsonPath("$.steps.length()").value(2))
                .andExpect(jsonPath("$.steps[0].sequence").value(1))
                .andExpect(jsonPath("$.steps[0].payment_method").value("wallet"))
                .andExpect(jsonPath("$.steps[0].status").value("captured"))
                .andExpect(jsonPath("$.steps[1].sequence").value(2))
                .andExpect(jsonPath("$.steps[1].payment_method").value("card"))
                .andExpect(jsonPath("$.steps[1].status").value("captured"))
                .andReturn().getResponse().getContentAsString());
        UUID orderId = UUID.fromString(response.get("order_id").asText().substring("ord_".length()));

        // The orchestrator's own records.
        assertThat(jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", orderId).query(String.class).single())
                .isEqualTo("CAPTURED");
        assertThat(jdbc.sql("SELECT sequence || ' ' || payment_method || ' ' || amount || ' ' || status FROM order_payment_steps WHERE order_id = :id ORDER BY sequence")
                .param("id", orderId).query(String.class).list())
                .containsExactly("1 WALLET 20000 CAPTURED", "2 CARD 30000 CAPTURED");
        assertThat(jdbc.sql("SELECT external_authorization_id FROM order_payment_steps WHERE order_id = :id ORDER BY sequence")
                .param("id", orderId).query(String.class).list())
                .containsExactly(response.at("/steps/0/authorization_id").asText(), response.at("/steps/1/authorization_id").asText())
                .allSatisfy(id -> assertThat(id).startsWith("auth_"));
        assertThat(jdbc.sql("SELECT event_type FROM saga_events WHERE order_id = :id ORDER BY created_at, id")
                .param("id", orderId).query(String.class).list())
                .containsExactly("ORDER_CREATED", "STEP_AUTHORIZED", "STEP_AUTHORIZED", "ORDER_AUTHORIZED",
                        "STEP_CAPTURED", "STEP_CAPTURED", "ORDER_CAPTURED");

        // What the services themselves hold: the amounts are gone for good, and captured under the spec's keys.
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(80_000);
        assertThat(balance(jdbc, CARD, card)).isEqualTo(70_000);
        assertThat(authorizations(jdbc, WALLET, orderId + ":")).isEqualTo(Map.of(orderId + ":1", "CAPTURED"));
        assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "CAPTURED"));
    }

    @Test
    void stepsAreCalledOneAtATimeInSequenceAndCaptureComesOnlyAfterEveryAuthorize() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String card = account(jdbc, CARD, 10_000);
        String key = UUID.randomUUID().toString();

        place(key, 500, step("wallet", 200, wallet), step("card", 300, card)).andExpect(status().isCreated());

        UUID orderId = orderId(key);
        InOrder calls = inOrder(gateway);
        calls.verify(gateway).authorize(WALLET, orderId + ":1", wallet, 200);
        calls.verify(gateway).authorize(CARD, orderId + ":2", card, 300);
        calls.verify(gateway).capture(eq(WALLET), eq(orderId + ":1:capture"), anyString());
        calls.verify(gateway).capture(eq(CARD), eq(orderId + ":2:capture"), anyString());
        verifyNoMoreInteractions(gateway);
    }

    @Test
    void nothingIsCapturedInAnyServiceUntilEveryStepHasAuthorized() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String card = account(jdbc, CARD, 10_000);
        String key = UUID.randomUUID().toString();
        List<Map<String, String>> seenAtAuthorize = new ArrayList<>();
        List<Map<String, String>> seenAtFirstCapture = new ArrayList<>();

        // Look inside both services at the moments that matter, then let the real call through.
        doAnswer(invocation -> {
            String stepKey = invocation.getArgument(1);
            String prefix = stepKey.substring(0, stepKey.indexOf(':') + 1);
            seenAtAuthorize.add(allAuthorizations(prefix));
            return invocation.callRealMethod();
        }).when(gateway).authorize(any(), anyString(), anyString(), anyLong());
        doAnswer(invocation -> {
            String stepKey = invocation.getArgument(1);
            if (stepKey.contains(":1:")) {
                seenAtFirstCapture.add(allAuthorizations(stepKey.substring(0, stepKey.indexOf(':') + 1)));
            }
            return invocation.callRealMethod();
        }).when(gateway).capture(any(), anyString(), anyString());

        place(key, 500, step("wallet", 200, wallet), step("card", 300, card)).andExpect(status().isCreated());

        String id = orderId(key).toString();
        // Before step 1 authorizes nothing exists; before step 2 authorizes only step 1 holds, uncaptured.
        assertThat(seenAtAuthorize).containsExactly(
                Map.of(),
                Map.of(id + ":1", "AUTHORIZED"));
        // When the very first capture goes out, both steps are authorized and nothing is captured yet.
        assertThat(seenAtFirstCapture).containsExactly(
                Map.of(id + ":1", "AUTHORIZED", id + ":2", "AUTHORIZED"));
    }

    @Test
    void aChainOfThreeStepsAcrossBothServicesCapturesInFull() throws Exception {
        String walletA = account(jdbc, WALLET, 1_000);
        String cardB = account(jdbc, CARD, 5_000);
        String walletC = account(jdbc, WALLET, 400);
        String key = UUID.randomUUID().toString();

        place(key, 1_700, step("wallet", 600, walletA), step("card", 900, cardB), step("WALLET", 200, walletC))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("captured"))
                .andExpect(jsonPath("$.steps[*].sequence").value(org.hamcrest.Matchers.contains(1, 2, 3)))
                .andExpect(jsonPath("$.steps[*].status").value(org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.is("captured"))));

        assertThat(balance(jdbc, WALLET, walletA)).isEqualTo(400);
        assertThat(balance(jdbc, CARD, cardB)).isEqualTo(4_100);
        assertThat(balance(jdbc, WALLET, walletC)).isEqualTo(200);
        String id = orderId(key).toString();
        assertThat(authorizations(jdbc, WALLET, id + ":")).containsOnly(
                Map.entry(id + ":1", "CAPTURED"), Map.entry(id + ":3", "CAPTURED"));
        assertThat(authorizations(jdbc, CARD, id + ":")).containsOnly(Map.entry(id + ":2", "CAPTURED"));
    }

    @Test
    void aSingleStepOrderWorksToo() throws Exception {
        String card = account(jdbc, CARD, 1_000);

        place(UUID.randomUUID().toString(), 1_000, step("card", 1_000, card))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("captured"));
        assertThat(balance(jdbc, CARD, card)).isZero();
    }

    @Test
    void invalidOrdersAreRejectedBeforeAnythingIsWritten() throws Exception {
        String wallet = account(jdbc, WALLET, 1_000);
        String acc = "\"account_id\":\"" + wallet + "\"";
        for (String body : new String[] {
                "{\"total_amount\":500,\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":400," + acc + "}]}", // sum
                "{\"total_amount\":0,\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":0," + acc + "}]}",
                "{\"total_amount\":-5,\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":-5," + acc + "}]}",
                "{\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":5," + acc + "}]}",
                "{\"total_amount\":5,\"currency\":\"rupees\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":5," + acc + "}]}",
                "{\"total_amount\":5,\"steps\":[{\"payment_method\":\"wallet\",\"amount\":5," + acc + "}]}",
                "{\"total_amount\":5,\"currency\":\"inr\",\"steps\":[]}",
                "{\"total_amount\":5,\"currency\":\"inr\"}",
                "{\"total_amount\":5,\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"paypal\",\"amount\":5," + acc + "}]}",
                "{\"total_amount\":5,\"currency\":\"inr\",\"steps\":[{\"amount\":5," + acc + "}]}",
                "{\"total_amount\":5,\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":5}]}",
                "{\"total_amount\":5,\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":0," + acc + "}]}",
                "{\"total_amount\":5.5,\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":5," + acc + "}]}",
                "{\"total_amount\":\"5\",\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":5," + acc + "}]}",
                "{\"total_amount\":9223372036854775807,\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":9223372036854775807," + acc
                        + "},{\"payment_method\":\"wallet\",\"amount\":1," + acc + "}]}",
                "not json", "[]", "null"}) {
            String key = UUID.randomUUID().toString();
            mvc.perform(post("/v1/orders").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("invalid_request"));
            assertThat(orderCount(key)).as(body).isZero();
        }
        String body = "{\"total_amount\":5,\"currency\":\"inr\",\"steps\":[{\"payment_method\":\"wallet\",\"amount\":5," + acc + "}]}";
        mvc.perform(post("/v1/orders").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        mvc.perform(post("/v1/orders").header("Idempotency-Key", "").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/v1/orders").header("Idempotency-Key", "k".repeat(256)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(1_000);
    }

    // ---- helpers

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

    private long orderCount(String key) {
        return jdbc.sql("SELECT COUNT(*) FROM orders WHERE idempotency_key = :key").param("key", key).query(Long.class).single();
    }

    /** Every authorization either service holds for the order whose key prefix is given, keyed by idempotency key. */
    private Map<String, String> allAuthorizations(String keyPrefix) {
        Map<String, String> all = new java.util.TreeMap<>(authorizations(jdbc, WALLET, keyPrefix));
        all.putAll(authorizations(jdbc, CARD, keyPrefix));
        return all;
    }
}
