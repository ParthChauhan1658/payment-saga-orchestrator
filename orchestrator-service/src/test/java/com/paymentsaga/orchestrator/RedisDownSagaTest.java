package com.paymentsaga.orchestrator;

import static com.paymentsaga.orchestrator.PaymentMethod.WALLET;
import static com.paymentsaga.orchestrator.SagaFixtures.account;
import static com.paymentsaga.orchestrator.SagaFixtures.balance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

/**
 * The application pointed at a port where no Redis is listening. The lock only prevents duplicate
 * orchestration, and the services' own idempotency keeps money right, so orders still go through.
 */
@SpringBootTest(properties = {"spring.config.name=orchestrator-service,orchestrator-service-test", "spring.data.redis.port=1"})
@AutoConfigureMockMvc
class RedisDownSagaTest {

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

    @Test
    void ordersStillCaptureWithoutTheLock() throws Exception {
        String wallet = account(jdbc, WALLET, 10_000);

        mvc.perform(post("/v1/orders").header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"total_amount":300,"currency":"inr","steps":[{"payment_method":"wallet","amount":300,"account_id":"%s"}]}
                                """.formatted(wallet)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("captured"));

        assertThat(balance(jdbc, WALLET, wallet)).isEqualTo(9_700);
    }
}
