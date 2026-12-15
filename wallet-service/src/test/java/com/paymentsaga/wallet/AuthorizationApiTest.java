package com.paymentsaga.wallet;

import static com.paymentsaga.wallet.WalletFixtures.authorizationCount;
import static com.paymentsaga.wallet.WalletFixtures.balance;
import static com.paymentsaga.wallet.WalletFixtures.authorizationStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Contract of authorize / capture / void against a real Postgres. */
@SpringBootTest(properties = "spring.config.name=wallet-service,wallet-service-test")
@AutoConfigureMockMvc
class AuthorizationApiTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectMapper json;

    UUID account;

    @BeforeEach
    void setUp() {
        account = WalletFixtures.account(jdbc, 1_000);
    }

    // ---- authorize

    @Test
    void authorizeHoldsTheAmountOffTheBalance() throws Exception {
        UUID authorization = authorize(key(), 300);

        assertThat(authorizationStatus(jdbc, authorization)).isEqualTo("AUTHORIZED");
        assertThat(balance(jdbc, account)).isEqualTo(700);
    }

    @Test
    void authorizeBeyondTheBalanceIsDeclinedAndLeavesTheBalanceAlone() throws Exception {
        String key = key();
        authorizeRequest(key, account, 1_001).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.authorization_id").isString());

        assertThat(balance(jdbc, account)).isEqualTo(1_000);
        assertThat(authorizationCount(jdbc, account)).isEqualTo(1);
    }

    @Test
    void authorizingTheWholeBalanceIsAllowed() throws Exception {
        authorize(key(), 1_000);
        assertThat(balance(jdbc, account)).isZero();
    }

    @Test
    void retryingAuthorizeReturnsTheSameAuthorizationAndDebitsOnce() throws Exception {
        String key = key();
        UUID first = authorize(key, 300);
        UUID retry = authorize(key, 300);

        assertThat(retry).isEqualTo(first);
        assertThat(balance(jdbc, account)).isEqualTo(700);
        assertThat(authorizationCount(jdbc, account)).isEqualTo(1);
    }

    @Test
    void aDeclinedAuthorizeStaysDeclinedOnRetryEvenAfterTheBalanceGrows() throws Exception {
        String key = key();
        authorizeRequest(key, account, 1_500).andExpect(jsonPath("$.status").value("FAILED"));
        jdbc.sql("UPDATE accounts SET balance = 5000 WHERE id = :id").param("id", account).update();

        authorizeRequest(key, account, 1_500).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));
        assertThat(balance(jdbc, account)).isEqualTo(5_000);
    }

    @Test
    void reusingAKeyWithADifferentAmountOrAccountIsRejected() throws Exception {
        String key = key();
        authorize(key, 300);

        authorizeRequest(key, account, 301).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error").value("idempotency_key_reused_with_different_params"));
        authorizeRequest(key, WalletFixtures.account(jdbc, 1_000), 300).andExpect(status().isUnprocessableEntity());
        assertThat(balance(jdbc, account)).isEqualTo(700);
    }

    @Test
    void unknownAccountIsNotFoundAndWritesNothing() throws Exception {
        String key = key();
        authorizeRequest(key, UUID.randomUUID(), 100).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("account_not_found"));

        assertThat(jdbc.sql("SELECT COUNT(*) FROM authorizations WHERE idempotency_key = :k")
                .param("k", key).query(Long.class).single()).isZero();
    }

    @Test
    void malformedAuthorizeRequestsAreRejected() throws Exception {
        String acc = "acc_" + account;
        for (String body : new String[] {
                "{\"account_id\":\"%s\",\"amount\":100}".formatted(acc),                              // no key
                "{\"idempotency_key\":\"\",\"account_id\":\"%s\",\"amount\":100}".formatted(acc),     // blank key
                "{\"idempotency_key\":\"%s\",\"account_id\":\"%s\",\"amount\":100}".formatted("k".repeat(256), acc),
                "{\"idempotency_key\":\"k\",\"amount\":100}",                                         // no account
                "{\"idempotency_key\":\"k\",\"account_id\":\"%s\",\"amount\":100}".formatted(account), // no acc_ prefix
                "{\"idempotency_key\":\"k\",\"account_id\":\"acc_1-1-1-1-1\",\"amount\":100}",
                "{\"idempotency_key\":\"k\",\"account_id\":\"%s\"}".formatted(acc),                   // no amount
                "{\"idempotency_key\":\"k\",\"account_id\":\"%s\",\"amount\":0}".formatted(acc),
                "{\"idempotency_key\":\"k\",\"account_id\":\"%s\",\"amount\":-5}".formatted(acc),
                "{\"idempotency_key\":\"k\",\"account_id\":\"%s\",\"amount\":100.5}".formatted(acc),  // not truncated
                "{\"idempotency_key\":\"k\",\"account_id\":\"%s\",\"amount\":\"100\"}".formatted(acc), // not coerced
                "not json", "[]", "null", ""}) {
            mvc.perform(post("/v1/authorize").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("invalid_request"));
        }
        assertThat(balance(jdbc, account)).isEqualTo(1_000);
    }

    // ---- capture

    @Test
    void captureSettlesTheHoldWithoutTouchingTheBalanceAgain() throws Exception {
        UUID authorization = authorize(key(), 300);

        operation("capture", key(), authorization).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CAPTURED"));

        assertThat(authorizationStatus(jdbc, authorization)).isEqualTo("CAPTURED");
        assertThat(balance(jdbc, account)).isEqualTo(700);
    }

    @Test
    void retryingCaptureWithTheSameOrANewKeySucceedsAgain() throws Exception {
        UUID authorization = authorize(key(), 300);
        String key = key();

        operation("capture", key, authorization).andExpect(jsonPath("$.status").value("CAPTURED"));
        operation("capture", key, authorization).andExpect(status().isOk());
        operation("capture", key(), authorization).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CAPTURED"));
        assertThat(balance(jdbc, account)).isEqualTo(700);
    }

    @Test
    void aCapturedAuthorizationCannotBeVoided() throws Exception {
        UUID authorization = authorize(key(), 300);
        operation("capture", key(), authorization);

        operation("void", key(), authorization).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("invalid_state"));
        assertThat(authorizationStatus(jdbc, authorization)).isEqualTo("CAPTURED");
        assertThat(balance(jdbc, account)).isEqualTo(700);
    }

    @Test
    void aDeclinedAuthorizationCannotBeCapturedOrVoided() throws Exception {
        String body = authorizeRequest(key(), account, 5_000).andReturn().getResponse().getContentAsString();
        UUID declined = PublicId.AUTHORIZATION.parse(json.readTree(body).get("authorization_id").asText());

        operation("capture", key(), declined).andExpect(status().isConflict());
        operation("void", key(), declined).andExpect(status().isConflict());
        assertThat(authorizationStatus(jdbc, declined)).isEqualTo("FAILED");
        assertThat(balance(jdbc, account)).isEqualTo(1_000);
    }

    // ---- void

    @Test
    void voidGivesTheExactAmountBackToTheBalance() throws Exception {
        UUID authorization = authorize(key(), 300);
        assertThat(balance(jdbc, account)).isEqualTo(700);

        operation("void", key(), authorization).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VOIDED"));

        assertThat(authorizationStatus(jdbc, authorization)).isEqualTo("VOIDED");
        assertThat(balance(jdbc, account)).isEqualTo(1_000);
    }

    @Test
    void retryingVoidWithTheSameOrANewKeyNeverRefundsTwice() throws Exception {
        UUID authorization = authorize(key(), 300);
        String key = key();

        operation("void", key, authorization);
        operation("void", key, authorization).andExpect(status().isOk());
        operation("void", key(), authorization).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VOIDED"));

        assertThat(balance(jdbc, account)).isEqualTo(1_000);
    }

    @Test
    void aVoidedAuthorizationCannotBeCaptured() throws Exception {
        UUID authorization = authorize(key(), 300);
        operation("void", key(), authorization);

        operation("capture", key(), authorization).andExpect(status().isConflict());
        assertThat(authorizationStatus(jdbc, authorization)).isEqualTo("VOIDED");
        assertThat(balance(jdbc, account)).isEqualTo(1_000);
    }

    // ---- lookup by key

    @Test
    void anAuthorizationCanBeLookedUpByTheKeyItWasCreatedWith() throws Exception {
        String key = "order-" + UUID.randomUUID() + ":2"; // the orchestrator's key shape, colon included
        UUID authorization = authorize(key, 300);

        mvc.perform(get("/v1/authorizations/by-key/" + key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorization_id").value("auth_" + authorization))
                .andExpect(jsonPath("$.status").value("AUTHORIZED"));

        operation("void", key(), authorization);
        mvc.perform(get("/v1/authorizations/by-key/" + key))
                .andExpect(jsonPath("$.status").value("VOIDED"));
    }

    @Test
    void aDeclinedAuthorizationIsFoundByKeyToo() throws Exception {
        String key = key();
        authorizeRequest(key, account, 5_000).andExpect(jsonPath("$.status").value("FAILED"));

        mvc.perform(get("/v1/authorizations/by-key/" + key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));
    }

    @Test
    void lookingUpAKeyThatCreatedNothingIsNotFound() throws Exception {
        mvc.perform(get("/v1/authorizations/by-key/" + key()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("authorization_not_found"));
    }

    @Test
    void lookupDoesNotChangeAnything() throws Exception {
        String key = key();
        authorize(key, 300);
        for (int i = 0; i < 3; i++) {
            mvc.perform(get("/v1/authorizations/by-key/" + key)).andExpect(status().isOk());
        }
        assertThat(balance(jdbc, account)).isEqualTo(700);
        assertThat(authorizationCount(jdbc, account)).isEqualTo(1);
    }

    // ---- capture / void keys

    @Test
    void anOperationKeyCannotBeReusedForAnotherAuthorizationOrOperation() throws Exception {
        UUID first = authorize(key(), 100);
        UUID second = authorize(key(), 100);
        String key = key();
        operation("capture", key, first);

        operation("capture", key, second).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error").value("idempotency_key_reused_with_different_params"));
        operation("void", key, first).andExpect(status().isUnprocessableEntity());

        // The rejected request changed nothing.
        assertThat(authorizationStatus(jdbc, second)).isEqualTo("AUTHORIZED");
        assertThat(authorizationStatus(jdbc, first)).isEqualTo("CAPTURED");
    }

    @Test
    void operationsOnAnUnknownAuthorizationAreNotFound() throws Exception {
        for (String path : new String[] {"capture", "void"}) {
            operation(path, key(), UUID.randomUUID()).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error").value("authorization_not_found"));
        }
    }

    @Test
    void malformedOperationRequestsAreRejected() throws Exception {
        for (String path : new String[] {"capture", "void"}) {
            for (String body : new String[] {
                    "{\"authorization_id\":\"auth_%s\"}".formatted(UUID.randomUUID()),   // no key
                    "{\"idempotency_key\":\"k\"}",                                       // no authorization
                    "{\"idempotency_key\":\"k\",\"authorization_id\":\"%s\"}".formatted(UUID.randomUUID()),
                    "{\"idempotency_key\":\"k\",\"authorization_id\":\"acc_%s\"}".formatted(UUID.randomUUID()),
                    "nope"}) {
                mvc.perform(post("/v1/" + path).contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isBadRequest());
            }
        }
    }

    // ---- helpers

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private UUID authorize(String key, long amount) throws Exception {
        String body = authorizeRequest(key, account, amount).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode response = json.readTree(body);
        assertThat(response.get("status").asText()).isEqualTo("AUTHORIZED");
        return PublicId.AUTHORIZATION.parse(response.get("authorization_id").asText());
    }

    private ResultActions authorizeRequest(String key, UUID accountId, long amount) throws Exception {
        return mvc.perform(post("/v1/authorize").contentType(MediaType.APPLICATION_JSON).content(
                "{\"idempotency_key\":\"%s\",\"account_id\":\"acc_%s\",\"amount\":%d}".formatted(key, accountId, amount)));
    }

    private ResultActions operation(String path, String key, UUID authorization) throws Exception {
        return mvc.perform(post("/v1/" + path).contentType(MediaType.APPLICATION_JSON).content(
                "{\"idempotency_key\":\"%s\",\"authorization_id\":\"auth_%s\"}".formatted(key, authorization)));
    }
}
