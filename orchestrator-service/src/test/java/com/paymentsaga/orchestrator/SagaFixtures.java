package com.paymentsaga.orchestrator;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Reads and writes the wallet and card schemas directly, so that tests can check what the services
 * really hold instead of what the orchestrator was told. Fresh random ids keep tests independent.
 */
final class SagaFixtures {

    private SagaFixtures() {
    }

    /** @return the account's public id, as the services expect it in requests */
    static String account(JdbcClient jdbc, PaymentMethod method, long balance) {
        UUID id = jdbc.sql("INSERT INTO " + schema(method) + ".accounts (balance, currency) VALUES (:balance, 'inr') RETURNING id")
                .param("balance", balance).query(UUID.class).single();
        return "acc_" + id;
    }

    static long balance(JdbcClient jdbc, PaymentMethod method, String publicAccountId) {
        return jdbc.sql("SELECT balance FROM " + schema(method) + ".accounts WHERE id = :id")
                .param("id", UUID.fromString(publicAccountId.substring("acc_".length()))).query(Long.class).single();
    }

    /** Statuses of the authorizations whose idempotency keys start with {@code keyPrefix}, keyed by key. */
    static java.util.Map<String, String> authorizations(JdbcClient jdbc, PaymentMethod method, String keyPrefix) {
        java.util.Map<String, String> byKey = new java.util.TreeMap<>();
        jdbc.sql("SELECT idempotency_key, status FROM " + schema(method) + ".authorizations WHERE idempotency_key LIKE :prefix")
                .param("prefix", keyPrefix + "%")
                .query((rs, n) -> byKey.put(rs.getString(1), rs.getString(2))).list();
        return byKey;
    }

    private static String schema(PaymentMethod method) {
        return method.name().toLowerCase(java.util.Locale.ROOT);
    }
}
