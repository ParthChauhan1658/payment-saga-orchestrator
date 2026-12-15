package com.paymentsaga.orchestrator;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The database itself refuses states the saga must never reach. */
@SpringBootTest(properties = "spring.config.name=orchestrator-service,orchestrator-service-test")
class OrchestratorSchemaTest {

    @Autowired
    JdbcClient jdbc;

    @Test
    void anIdempotencyKeyCanOwnOnlyOneOrder() {
        String key = UUID.randomUUID().toString();
        order(key, "INITIATED");

        assertThatThrownBy(() -> order(key, "INITIATED")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void anOrderCannotHaveTwoStepsWithTheSameSequence() {
        UUID order = order(UUID.randomUUID().toString(), "INITIATED");
        step(order, 1, "WALLET", "PENDING");

        assertThatThrownBy(() -> step(order, 1, "CARD", "PENDING")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void unknownStatusesAndMethodsAreRefused() {
        UUID order = order(UUID.randomUUID().toString(), "INITIATED");

        assertThatThrownBy(() -> order(UUID.randomUUID().toString(), "DONE")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> step(order, 1, "WALLET", "SETTLED")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> step(order, 2, "PAYPAL", "PENDING")).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void stepsAndEventsCannotPointAtAMissingOrder() {
        assertThatThrownBy(() -> step(UUID.randomUUID(), 1, "WALLET", "PENDING")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("INSERT INTO saga_events (order_id, event_type, payload) VALUES (:id, 'X', '{}'::jsonb)")
                .param("id", UUID.randomUUID()).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    private UUID order(String key, String status) {
        return jdbc.sql("INSERT INTO orders (idempotency_key, request_hash, total_amount, currency, status) VALUES (:key, 'h', 100, 'inr', :status) RETURNING id")
                .param("key", key).param("status", status).query(UUID.class).single();
    }

    private void step(UUID order, int sequence, String method, String status) {
        jdbc.sql("INSERT INTO order_payment_steps (order_id, sequence, payment_method, account_id, amount, status) VALUES (:o, :s, :m, 'acc', 100, :st)")
                .param("o", order).param("s", sequence).param("m", method).param("st", status).update();
    }
}
