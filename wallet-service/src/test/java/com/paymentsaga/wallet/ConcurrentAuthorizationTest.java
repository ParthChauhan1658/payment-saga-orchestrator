package com.paymentsaga.wallet;

import static com.paymentsaga.wallet.WalletFixtures.authorizationCount;
import static com.paymentsaga.wallet.WalletFixtures.authorizationStatus;
import static com.paymentsaga.wallet.WalletFixtures.balance;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The balance must stay exact when requests race: real HTTP server, real Postgres, every request on its
 * own thread, all released together. With no Redis in front, the database alone is what holds.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // Enough connections for every request to be inside the database at once, plus the test's own.
        properties = {"spring.config.name=wallet-service,wallet-service-test", "spring.datasource.hikari.maximum-pool-size=55"})
@DirtiesContext // hands those connections back to Postgres
class ConcurrentAuthorizationTest {

    private static final int REQUESTS = 50;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectMapper json;

    final ExecutorService executor = Executors.newFixedThreadPool(REQUESTS);
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @RepeatedTest(5)
    void fiftyParallelAuthorizesWithOneKeyHoldTheAmountOnce() throws Exception {
        UUID account = WalletFixtures.account(jdbc, 1_000);
        String key = UUID.randomUUID().toString();

        List<HttpResponse<String>> responses = race(REQUESTS, i -> authorize(key, account, 300));

        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(200);
        assertThat(responses).extracting(HttpResponse::body).containsOnly(responses.get(0).body());
        assertThat(responses.get(0).body()).contains("\"status\":\"AUTHORIZED\"");
        assertThat(authorizationCount(jdbc, account)).isEqualTo(1);
        assertThat(balance(jdbc, account)).isEqualTo(700);
    }

    @RepeatedTest(5)
    void parallelAuthorizesWithDifferentKeysNeverOverdrawTheAccount() throws Exception {
        // Room for exactly 10 of the 50 holds.
        UUID account = WalletFixtures.account(jdbc, 1_000);

        List<HttpResponse<String>> responses = race(REQUESTS, i -> authorize(UUID.randomUUID().toString(), account, 100));

        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(200);
        assertThat(responses.stream().filter(r -> r.body().contains("\"status\":\"AUTHORIZED\"")).count()).isEqualTo(10);
        assertThat(responses.stream().filter(r -> r.body().contains("\"status\":\"FAILED\"")).count()).isEqualTo(40);
        assertThat(balance(jdbc, account)).isZero();
        // Money is conserved: what is left plus what is held is what we started with.
        assertThat(jdbc.sql("SELECT COALESCE(SUM(amount), 0) FROM authorizations WHERE account_id = :id AND status = 'AUTHORIZED'")
                .param("id", account).query(Long.class).single()).isEqualTo(1_000);
        assertThat(authorizationCount(jdbc, account)).isEqualTo(REQUESTS);
    }

    @Test
    void oneKeyRacedWithTwoDifferentAmountsLetsExactlyOneWin() throws Exception {
        UUID account = WalletFixtures.account(jdbc, 1_000);
        String key = UUID.randomUUID().toString();

        List<HttpResponse<String>> responses = race(REQUESTS, i -> authorize(key, account, i % 2 == 0 ? 100 : 200));

        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(200, 422);
        long winningAmount = jdbc.sql("SELECT amount FROM authorizations WHERE idempotency_key = :key")
                .param("key", key).query(Long.class).single();
        assertThat(winningAmount).isIn(100L, 200L);
        assertThat(authorizationCount(jdbc, account)).isEqualTo(1);
        assertThat(balance(jdbc, account)).isEqualTo(1_000 - winningAmount);
        // Every accepted request got the winner's authorization; every other one was told the key is taken.
        assertThat(responses).filteredOn(r -> r.statusCode() == 422)
                .allSatisfy(r -> assertThat(r.body()).contains("idempotency_key_reused_with_different_params"));
    }

    @RepeatedTest(5)
    void captureAndVoidRacingOnOneAuthorizationLetExactlyOneKindWin() throws Exception {
        UUID account = WalletFixtures.account(jdbc, 1_000);
        UUID authorization = authorizeOnce(account, 300);
        assertThat(balance(jdbc, account)).isEqualTo(700);

        // Half capture, half void, every request with a key of its own.
        List<HttpResponse<String>> responses = race(REQUESTS,
                i -> operation(i % 2 == 0 ? "capture" : "void", UUID.randomUUID().toString(), authorization));

        String finalStatus = authorizationStatus(jdbc, authorization);
        assertThat(finalStatus).isIn("CAPTURED", "VOIDED");
        String winner = finalStatus.equals("CAPTURED") ? "capture" : "void";
        // The winning kind succeeded every time; the losing kind was refused every time.
        for (int i = 0; i < REQUESTS; i++) {
            boolean winnerKind = (i % 2 == 0) == winner.equals("capture");
            assertThat(responses.get(i).statusCode()).as("request %d (%s)", i, i % 2 == 0 ? "capture" : "void")
                    .isEqualTo(winnerKind ? 200 : 409);
        }
        // Funds were released exactly once if voided, and stay held if captured.
        assertThat(balance(jdbc, account)).isEqualTo(finalStatus.equals("VOIDED") ? 1_000 : 700);
    }

    @RepeatedTest(5)
    void parallelVoidsWithDistinctKeysRefundOnce() throws Exception {
        UUID account = WalletFixtures.account(jdbc, 1_000);
        UUID authorization = authorizeOnce(account, 300);

        List<HttpResponse<String>> responses = race(REQUESTS, i -> operation("void", UUID.randomUUID().toString(), authorization));

        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(200);
        assertThat(authorizationStatus(jdbc, authorization)).isEqualTo("VOIDED");
        assertThat(balance(jdbc, account)).isEqualTo(1_000);
    }

    @Test
    void oneOperationKeyRacedAcrossTwoAuthorizationsAppliesToExactlyOne() throws Exception {
        UUID account = WalletFixtures.account(jdbc, 1_000);
        UUID first = authorizeOnce(account, 100);
        UUID second = authorizeOnce(account, 100);
        String key = UUID.randomUUID().toString();

        List<HttpResponse<String>> responses = race(REQUESTS, i -> operation("void", key, i % 2 == 0 ? first : second));

        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(200, 422);
        List<String> statuses = List.of(authorizationStatus(jdbc, first), authorizationStatus(jdbc, second));
        assertThat(statuses).containsExactlyInAnyOrder("VOIDED", "AUTHORIZED");
        assertThat(balance(jdbc, account)).isEqualTo(900); // 800 after both holds, plus one 100 released
    }

    // ---- helpers

    /** Starts every request on its own thread, releases them together, and returns responses in request order. */
    private List<HttpResponse<String>> race(int count, java.util.function.IntFunction<HttpRequest> requestFor) throws Exception {
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            HttpRequest request = requestFor.apply(i);
            Callable<HttpResponse<String>> call = () -> {
                ready.countDown();
                start.await();
                return http.send(request, HttpResponse.BodyHandlers.ofString());
            };
            futures.add(executor.submit(call));
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).as("all threads ready").isTrue();
        start.countDown();
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : futures) {
            responses.add(future.get(30, TimeUnit.SECONDS));
        }
        assertThat(responses).hasSize(count);
        return responses;
    }

    private UUID authorizeOnce(UUID account, long amount) throws Exception {
        HttpResponse<String> response = http.send(authorize(UUID.randomUUID().toString(), account, amount),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return PublicId.AUTHORIZATION.parse(json.readTree(response.body()).get("authorization_id").asText());
    }

    private HttpRequest authorize(String key, UUID account, long amount) {
        return post("/v1/authorize",
                "{\"idempotency_key\":\"%s\",\"account_id\":\"acc_%s\",\"amount\":%d}".formatted(key, account, amount));
    }

    private HttpRequest operation(String path, String key, UUID authorization) {
        return post("/v1/" + path,
                "{\"idempotency_key\":\"%s\",\"authorization_id\":\"auth_%s\"}".formatted(key, authorization));
    }

    private HttpRequest post(String path, String body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }
}
