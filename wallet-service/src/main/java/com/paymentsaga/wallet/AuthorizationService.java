package com.paymentsaga.wallet;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Balance-backed authorize / capture / void. An authorization is a hold: the amount leaves the
 * balance when authorized, comes back if voided, and stays gone once captured.
 *
 * <p>Each operation is idempotent through a UNIQUE idempotency key, enforced by the database, so a
 * caller can retry after a timeout without knowing whether the first attempt landed.
 */
@Service
public class AuthorizationService {

    private final JdbcClient jdbc;

    public AuthorizationService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Holds {@code amount} on the account, or records a FAILED authorization if the balance is too low.
     * A retry with the same key returns the first attempt's outcome, even if the balance has changed since.
     *
     * @throws IdempotencyKeyReusedException if the key was first used for a different account or amount
     * @throws AccountNotFoundException if the account does not exist (nothing is written)
     */
    @Transactional
    public Authorization authorize(String key, UUID accountId, long amount) {
        Optional<Authorization> existing = findByKey(key);
        if (existing.isPresent()) {
            return sameRequest(existing.get(), accountId, amount);
        }
        boolean accountExists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM accounts WHERE id = :id)")
                .param("id", accountId).query(Boolean.class).single();
        if (!accountExists) {
            throw new AccountNotFoundException();
        }

        // The row goes in first. Only the request that wins the key goes on to touch the balance, so a
        // concurrent duplicate can never debit twice. The tentative status is invisible until commit.
        Optional<UUID> id = jdbc.sql("""
                INSERT INTO authorizations (idempotency_key, account_id, amount, status)
                VALUES (:key, :account, :amount, 'AUTHORIZED')
                ON CONFLICT (idempotency_key) DO NOTHING
                RETURNING id
                """)
                .param("key", key)
                .param("account", accountId)
                .param("amount", amount)
                .query(UUID.class)
                .optional();
        if (id.isEmpty()) {
            // Lost the race. The insert waited for the winner to finish, so its row is committed and visible.
            return sameRequest(findByKey(key).orElseThrow(
                    () -> new IllegalStateException("idempotency key is taken but has no row")), accountId, amount);
        }

        // Atomic check-and-debit: concurrent authorizations cannot overdraw the account.
        int debited = jdbc.sql("UPDATE accounts SET balance = balance - :amount WHERE id = :id AND balance >= :amount")
                .param("amount", amount)
                .param("id", accountId)
                .update();
        String status = debited == 1 ? Authorization.AUTHORIZED : Authorization.FAILED;
        if (debited == 0) {
            jdbc.sql("UPDATE authorizations SET status = 'FAILED' WHERE id = :id").param("id", id.get()).update();
        }
        return new Authorization(id.get(), accountId, amount, status);
    }

    /** Settles an AUTHORIZED hold. Capturing an already captured authorization succeeds again. */
    @Transactional
    public String capture(String key, UUID authorizationId) {
        return transition(key, authorizationId, "CAPTURE", Authorization.CAPTURED);
    }

    /** Releases an AUTHORIZED hold back to the balance. Voiding an already voided authorization succeeds again. */
    @Transactional
    public String voidAuthorization(String key, UUID authorizationId) {
        return transition(key, authorizationId, "VOID", Authorization.VOIDED);
    }

    private String transition(String key, UUID authorizationId, String operation, String target) {
        Optional<Operation> done = findOperation(key);
        if (done.isPresent()) {
            return replay(done.get(), authorizationId, operation, target);
        }

        // The row lock serializes capture against void (and duplicates of either) on one authorization.
        Authorization authorization = jdbc.sql("""
                SELECT id, account_id, amount, status FROM authorizations WHERE id = :id FOR UPDATE
                """)
                .param("id", authorizationId)
                .query((rs, rowNum) -> new Authorization(
                        rs.getObject("id", UUID.class), rs.getObject("account_id", UUID.class),
                        rs.getLong("amount"), rs.getString("status")))
                .optional()
                .orElseThrow(AuthorizationNotFoundException::new);

        if (Authorization.AUTHORIZED.equals(authorization.status())) {
            jdbc.sql("UPDATE authorizations SET status = :status WHERE id = :id")
                    .param("status", target).param("id", authorizationId).update();
            if (Authorization.VOIDED.equals(target)) {
                jdbc.sql("UPDATE accounts SET balance = balance + :amount WHERE id = :id")
                        .param("amount", authorization.amount()).param("id", authorization.accountId()).update();
            }
        } else if (!target.equals(authorization.status())) {
            throw new InvalidStateException();
        }

        int recorded = jdbc.sql("""
                INSERT INTO authorization_operations (idempotency_key, authorization_id, operation)
                VALUES (:key, :authorization, :operation)
                ON CONFLICT (idempotency_key) DO NOTHING
                """)
                .param("key", key)
                .param("authorization", authorizationId)
                .param("operation", operation)
                .update();
        if (recorded == 0) {
            // The key was taken by a request that committed since the check above. Same request: fine.
            // Different request: throwing rolls back this transition.
            return replay(findOperation(key).orElseThrow(
                    () -> new IllegalStateException("idempotency key is taken but has no row")),
                    authorizationId, operation, target);
        }
        return target;
    }

    private static String replay(Operation done, UUID authorizationId, String operation, String target) {
        if (!done.authorizationId().equals(authorizationId) || !done.operation().equals(operation)) {
            throw new IdempotencyKeyReusedException();
        }
        return target;
    }

    private static Authorization sameRequest(Authorization found, UUID accountId, long amount) {
        if (!found.accountId().equals(accountId) || found.amount() != amount) {
            throw new IdempotencyKeyReusedException();
        }
        return found;
    }

    /** The authorization created under an authorize call's idempotency key, if any. */
    @Transactional(readOnly = true)
    public Optional<Authorization> findByKey(String key) {
        return jdbc.sql("SELECT id, account_id, amount, status FROM authorizations WHERE idempotency_key = :key")
                .param("key", key)
                .query((rs, rowNum) -> new Authorization(
                        rs.getObject("id", UUID.class), rs.getObject("account_id", UUID.class),
                        rs.getLong("amount"), rs.getString("status")))
                .optional();
    }

    private Optional<Operation> findOperation(String key) {
        return jdbc.sql("SELECT authorization_id, operation FROM authorization_operations WHERE idempotency_key = :key")
                .param("key", key)
                .query((rs, rowNum) -> new Operation(rs.getObject("authorization_id", UUID.class), rs.getString("operation")))
                .optional();
    }

    private record Operation(UUID authorizationId, String operation) {
    }
}
