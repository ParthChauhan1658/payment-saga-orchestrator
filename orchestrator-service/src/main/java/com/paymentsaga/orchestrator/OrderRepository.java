package com.paymentsaga.orchestrator;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Every method is its own short transaction. The saga makes HTTP calls between them and must never
 * hold a database transaction open across one.
 */
@Repository
public class OrderRepository {

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public OrderRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * Creates the order, or returns empty if the key already belongs to one. The UNIQUE constraint on the key
     * decides: of any number of simultaneous creators exactly one inserts, and the others wait for it to commit.
     */
    @Transactional
    public Optional<Order> create(String idempotencyKey, String requestHash, long totalAmount, String currency,
                                  List<StepSpec> steps) {
        Optional<UUID> inserted = jdbc.sql("""
                INSERT INTO orders (idempotency_key, request_hash, total_amount, currency, status)
                VALUES (:key, :hash, :total, :currency, 'INITIATED')
                ON CONFLICT (idempotency_key) DO NOTHING
                RETURNING id
                """)
                .param("key", idempotencyKey)
                .param("hash", requestHash)
                .param("total", totalAmount)
                .param("currency", currency)
                .query(UUID.class)
                .optional();
        if (inserted.isEmpty()) {
            return Optional.empty();
        }
        UUID orderId = inserted.get();
        int sequence = 1;
        for (StepSpec step : steps) {
            jdbc.sql("""
                    INSERT INTO order_payment_steps (order_id, sequence, payment_method, account_id, amount, status)
                    VALUES (:order, :sequence, :method, :account, :amount, 'PENDING')
                    """)
                    .param("order", orderId)
                    .param("sequence", sequence++)
                    .param("method", step.method().name())
                    .param("account", step.accountId())
                    .param("amount", step.amount())
                    .update();
        }
        recordEvent(orderId, "ORDER_CREATED", Map.of("total_amount", totalAmount, "currency", currency, "steps", steps.size()));
        return Optional.of(load(orderId));
    }

    public Optional<Order> findByKey(String idempotencyKey) {
        return jdbc.sql("SELECT id FROM orders WHERE idempotency_key = :key")
                .param("key", idempotencyKey).query(UUID.class).optional().map(this::load);
    }

    /** Moves the order to {@code status}; {@code eventType}, when given, is recorded in the same transaction. */
    @Transactional
    public void transition(UUID orderId, String status, String eventType) {
        transition(orderId, status, eventType, Map.of("status", status));
    }

    @Transactional
    public void transition(UUID orderId, String status, String eventType, Map<String, ?> payload) {
        jdbc.sql("UPDATE orders SET status = :status, updated_at = now() WHERE id = :id")
                .param("status", status).param("id", orderId).update();
        if (eventType != null) {
            recordEvent(orderId, eventType, payload);
        }
    }

    /** Records something that happened without changing any status. */
    @Transactional
    public void event(UUID orderId, String eventType, Map<String, ?> payload) {
        recordEvent(orderId, eventType, payload);
    }

    /** {@code outcomeUnknown}: the call failed in a way that leaves it unclear whether the service applied it. */
    @Transactional
    public void stepFailed(OrderStep step, UUID orderId, String reason, boolean outcomeUnknown, String detail) {
        stepFailed(step, orderId, reason, outcomeUnknown, null, detail);
    }

    /** @param resolution how a lost reply was settled by asking the service ({@code not_applied}, {@code declined}), or null */
    @Transactional
    public void stepFailed(OrderStep step, UUID orderId, String reason, boolean outcomeUnknown, String resolution,
                           String detail) {
        jdbc.sql("UPDATE order_payment_steps SET status = 'FAILED', updated_at = now() WHERE id = :id")
                .param("id", step.id()).update();
        Map<String, Object> payload = new java.util.LinkedHashMap<>(Map.of(
                "sequence", step.sequence(), "payment_method", step.method().name(), "amount", step.amount(),
                "reason", reason, "outcome_unknown", outcomeUnknown, "detail", detail));
        if (resolution != null) {
            payload.put("resolution", resolution);
        }
        recordEvent(orderId, "STEP_FAILED", payload);
    }

    /**
     * The authorize call's reply was lost, but the service has the hold. The step is recorded as holding it, so
     * that compensation voids it like any other, and STEP_FAILED says what was found.
     */
    @Transactional
    public void stepFailedWithHold(OrderStep step, UUID orderId, String authorizationId, String detail) {
        jdbc.sql("""
                UPDATE order_payment_steps SET status = 'AUTHORIZED', external_authorization_id = :auth, updated_at = now()
                WHERE id = :id
                """)
                .param("auth", authorizationId).param("id", step.id()).update();
        recordEvent(orderId, "STEP_FAILED", Map.of(
                "sequence", step.sequence(), "payment_method", step.method().name(), "amount", step.amount(),
                "reason", "unavailable", "outcome_unknown", false, "resolution", "hold_found",
                "authorization_id", authorizationId, "detail", detail));
    }

    @Transactional
    public void stepVoided(OrderStep step, UUID orderId) {
        updateStep(step, orderId, OrderStep.VOIDED, step.externalAuthorizationId(), "STEP_VOIDED");
    }

    @Transactional
    public void stepAuthorized(OrderStep step, UUID orderId, String authorizationId) {
        updateStep(step, orderId, OrderStep.AUTHORIZED, authorizationId, "STEP_AUTHORIZED");
    }

    @Transactional
    public void stepCaptured(OrderStep step, UUID orderId) {
        updateStep(step, orderId, OrderStep.CAPTURED, step.externalAuthorizationId(), "STEP_CAPTURED");
    }

    /**
     * Another run already took this step further than authorized (to {@code observedStatus}). The step is recorded
     * as authorized, which it still is as far as this run's remaining work goes, and the event says what was seen.
     */
    @Transactional
    public void stepAdopted(OrderStep step, UUID orderId, String authorizationId, String observedStatus) {
        updateStep(step, orderId, OrderStep.AUTHORIZED, authorizationId, "STEP_AUTHORIZED", Map.of("observed_status", observedStatus));
    }

    private void updateStep(OrderStep step, UUID orderId, String status, String authorizationId, String eventType) {
        updateStep(step, orderId, status, authorizationId, eventType, Map.of());
    }

    private void updateStep(OrderStep step, UUID orderId, String status, String authorizationId, String eventType,
                            Map<String, ?> extra) {
        jdbc.sql("""
                UPDATE order_payment_steps SET status = :status, external_authorization_id = :auth, updated_at = now()
                WHERE id = :id
                """)
                .param("status", status).param("auth", authorizationId).param("id", step.id()).update();
        Map<String, Object> payload = new java.util.LinkedHashMap<>(Map.of(
                "sequence", step.sequence(), "payment_method", step.method().name(),
                "amount", step.amount(), "authorization_id", authorizationId));
        payload.putAll(extra);
        recordEvent(orderId, eventType, payload);
    }

    public Order load(UUID orderId) {
        List<OrderStep> steps = jdbc.sql("""
                SELECT id, sequence, payment_method, account_id, amount, status, external_authorization_id
                FROM order_payment_steps WHERE order_id = :id ORDER BY sequence
                """)
                .param("id", orderId)
                .query((rs, rowNum) -> new OrderStep(
                        rs.getObject("id", UUID.class), rs.getInt("sequence"),
                        PaymentMethod.valueOf(rs.getString("payment_method")), rs.getString("account_id"),
                        rs.getLong("amount"), rs.getString("status"), rs.getString("external_authorization_id")))
                .list();
        return jdbc.sql("SELECT idempotency_key, request_hash, total_amount, currency, status FROM orders WHERE id = :id")
                .param("id", orderId)
                .query((rs, rowNum) -> new Order(orderId, rs.getString("idempotency_key"), rs.getString("request_hash"), rs.getLong("total_amount"),
                        rs.getString("currency"), rs.getString("status"), steps))
                .single();
    }

    /**
     * The result of a finished order, rebuilt from what was recorded, so that a retry gets the same answer the
     * first request did. For a compensated order the failed step and reason come from its ORDER_FAILED event.
     */
    public SagaResult resultOf(Order order) {
        if (!Order.COMPENSATED.equals(order.status())) {
            return new SagaResult(order, null, null);
        }
        // More than one ORDER_FAILED can exist if overlapping runs each failed the order. The first one is the
        // cause, and unlike "the latest" it never changes as more duplicates arrive, so retries keep getting the
        // same answer.
        String payload = jdbc.sql("""
                SELECT payload::text FROM saga_events WHERE order_id = :id AND event_type = 'ORDER_FAILED'
                ORDER BY created_at, id LIMIT 1
                """)
                .param("id", order.id()).query(String.class).optional()
                .orElseThrow(() -> new IllegalStateException("compensated order " + order.id() + " has no ORDER_FAILED event"));
        try {
            com.fasterxml.jackson.databind.JsonNode failure = json.readTree(payload);
            return new SagaResult(order, failure.get("failed_step").asInt(), failure.get("reason").asText());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable ORDER_FAILED payload for order " + order.id(), e);
        }
    }

    private void recordEvent(UUID orderId, String eventType, Map<String, ?> payload) {
        try {
            jdbc.sql("INSERT INTO saga_events (order_id, event_type, payload) VALUES (:order, :type, CAST(:payload AS jsonb))")
                    .param("order", orderId)
                    .param("type", eventType)
                    .param("payload", json.writeValueAsString(payload))
                    .update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("event payload is not serializable", e);
        }
    }
}
