package com.paymentsaga.wallet;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Creates rows with fresh random ids, so tests do not depend on an empty database. */
public final class WalletFixtures {

    private WalletFixtures() {
    }

    public static UUID account(JdbcClient jdbc, long balance) {
        return jdbc.sql("INSERT INTO accounts (balance, currency) VALUES (:balance, 'inr') RETURNING id")
                .param("balance", balance)
                .query(UUID.class)
                .single();
    }

    public static long balance(JdbcClient jdbc, UUID account) {
        return jdbc.sql("SELECT balance FROM accounts WHERE id = :id").param("id", account).query(Long.class).single();
    }

    public static String authorizationStatus(JdbcClient jdbc, UUID authorization) {
        return jdbc.sql("SELECT status FROM authorizations WHERE id = :id")
                .param("id", authorization).query(String.class).single();
    }

    public static long authorizationCount(JdbcClient jdbc, UUID account) {
        return jdbc.sql("SELECT COUNT(*) FROM authorizations WHERE account_id = :id")
                .param("id", account).query(Long.class).single();
    }
}
