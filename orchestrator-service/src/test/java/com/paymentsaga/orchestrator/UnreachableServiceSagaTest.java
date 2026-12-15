package com.paymentsaga.orchestrator;

import static com.paymentsaga.orchestrator.PaymentMethod.CARD;
import static com.paymentsaga.orchestrator.PaymentMethod.WALLET;
import static com.paymentsaga.orchestrator.SagaFixtures.account;
import static com.paymentsaga.orchestrator.SagaFixtures.balance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.ServerSocket;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** The card service is not running at all: nothing listens on its port, so every connection is refused. */
@SpringBootTest(properties = "spring.config.name=orchestrator-service,orchestrator-service-test")
@AutoConfigureMockMvc
class UnreachableServiceSagaTest {

    static final int DEAD_PORT = freePort();

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        registry.add("saga.services.wallet.url", () -> SagaServices.get().walletUrl);
        registry.add("saga.services.card.url", () -> "http://localhost:" + DEAD_PORT);
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Test
    void aServiceThatIsDownCompensatesTheStepsThatDidAuthorize() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);
        String card = account(jdbc, CARD, 10_000);
        String key = UUID.randomUUID().toString();

        mvc.perform(post("/v1/orders").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"total_amount":500,"currency":"inr","steps":[
                          {"payment_method":"wallet","amount":200,"account_id":"%s"},
                          {"payment_method":"card","amount":300,"account_id":"%s"}]}
                        """.formatted(wallet, card)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(2))
                .andExpect(jsonPath("$.failure_reason").value("unavailable"));

        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(10_000);
        assertThat(balance(jdbc, CARD, card)).isEqualTo(10_000);
        // The lookup cannot reach the service either, so here the outcome really is unknown.
        assertThat(jdbc.sql("SELECT payload ->> 'outcome_unknown' FROM saga_events WHERE order_id = (SELECT id FROM orders WHERE idempotency_key = :k) AND event_type = 'STEP_FAILED'")
                .param("k", key).query(String.class).single()).isEqualTo("true");
    }

    @Test
    void aServiceThatIsDownAtTheFirstStepFailsTheOrderWithNothingToVoid() throws Exception {
        String card = account(jdbc, CARD, 10_000);

        mvc.perform(post("/v1/orders").header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"total_amount":300,"currency":"inr","steps":[{"payment_method":"card","amount":300,"account_id":"%s"}]}
                        """.formatted(card)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("compensated"))
                .andExpect(jsonPath("$.failed_step").value(1));
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
