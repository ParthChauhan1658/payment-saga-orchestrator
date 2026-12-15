package com.paymentsaga.orchestrator;

import static com.paymentsaga.orchestrator.PaymentMethod.CARD;
import static com.paymentsaga.orchestrator.PaymentMethod.WALLET;
import static com.paymentsaga.orchestrator.SagaFixtures.account;
import static com.paymentsaga.orchestrator.SagaFixtures.authorizations;
import static com.paymentsaga.orchestrator.SagaFixtures.balance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 50 simultaneous {@code POST /v1/orders} with one idempotency key must run the saga exactly once.
 * Real HTTP server, real Postgres, real Redis, and the real wallet and card services.
 *
 * <p>Run twice over: with the Redis lock, and with it switched off so that only the services' own
 * per-call idempotency stands between the duplicates and a double charge. Money comes out right either
 * way. What the lock buys is that the saga itself runs once instead of fifty times.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // Enough connections for every request to be inside the database at once, plus the test's own.
        properties = {"spring.config.name=orchestrator-service,orchestrator-service-test",
                "spring.datasource.hikari.maximum-pool-size=55"})
@DirtiesContext // hands those connections back to Postgres
class ConcurrentOrderTest {

    private static final int REQUESTS = 50;

    @DynamicPropertySource
    static void services(DynamicPropertyRegistry registry) {
        SagaServices services = SagaServices.get();
        registry.add("saga.services.wallet.url", () -> services.walletUrl);
        registry.add("saga.services.card.url", () -> services.cardUrl);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @MockitoSpyBean
    HttpPaymentMethodGateway gateway;

    @MockitoSpyBean
    OrderLock lock;

    final ExecutorService executor = Executors.newFixedThreadPool(REQUESTS);
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    String walletAccount;
    String cardAccount;
    String key;
    String body;

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        walletAccount = account(jdbc, WALLET, 100_000);
        cardAccount = account(jdbc, CARD, 100_000);
        key = UUID.randomUUID().toString();
        body = """
                {"total_amount":50000,"currency":"inr","steps":[
                  {"payment_method":"wallet","amount":20000,"account_id":"%s"},
                  {"payment_method":"card","amount":30000,"account_id":"%s"}]}
                """.formatted(walletAccount, cardAccount);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    /**
     * The winner is held inside the saga until every other request has been turned away at the lock, so the
     * overlap is certain rather than a matter of timing.
     */
    @RepeatedTest(3)
    void fiftyDuplicatesWithTheLockOnRunTheSagaOnceAndTheRestAreTurnedAway() throws Exception {
        CountDownLatch refused = new CountDownLatch(REQUESTS - 1);
        doAnswer(invocation -> {
            try {
                return invocation.callRealMethod();
            } catch (OrderInProgressException e) {
                refused.countDown();
                throw e;
            }
        }).when(lock).whileLocked(any(), any());
        doAnswer(invocation -> {
            assertThat(refused.await(20, TimeUnit.SECONDS)).as("every duplicate was refused while the saga ran").isTrue();
            return invocation.callRealMethod();
        }).when(gateway).authorize(any(), anyString(), anyString(), anyLong());

        List<HttpResponse<String>> responses = collect(fireSimultaneously());

        assertThat(responses).filteredOn(r -> r.statusCode() == 201).hasSize(1);
        assertThat(responses).filteredOn(r -> r.statusCode() == 409).hasSize(REQUESTS - 1)
                .allSatisfy(r -> assertThat(r.body()).isEqualTo("{\"error\":\"request_in_progress\"}"));
        String captured = responses.stream().filter(r -> r.statusCode() == 201).findFirst().orElseThrow().body();
        assertThat(captured).contains("\"status\":\"captured\"");
        assertSagaRanOnce(captured);

        // The lock was released: a client that got 409 can retry and is handed the finished result, unchanged.
        HttpResponse<String> retry = http.send(orderRequest(), HttpResponse.BodyHandlers.ofString());
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.body()).isEqualTo(captured);
        verify(gateway, times(1)).authorize(eq(WALLET), anyString(), anyString(), anyLong());
        assertSagaRanOnce(captured);
    }

    /** No gates at all: whatever interleaving the machine produces, the saga still runs exactly once. */
    @RepeatedTest(5)
    void fiftyDuplicatesWithTheLockOnNeverRunTheSagaTwiceWhateverTheTiming() throws Exception {
        List<HttpResponse<String>> responses = collect(fireSimultaneously());

        System.out.printf("RESULT natural-race %s%n", responses.stream().collect(
                java.util.stream.Collectors.groupingBy(HttpResponse::statusCode, TreeMap::new, java.util.stream.Collectors.counting())));
        // A duplicate is either turned away mid-run (409) or arrives after the run and gets the cached result.
        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(201, 409).contains(201);
        assertThat(responses).filteredOn(r -> r.statusCode() == 409)
                .allSatisfy(r -> assertThat(r.body()).isEqualTo("{\"error\":\"request_in_progress\"}"));
        List<String> accepted = responses.stream().filter(r -> r.statusCode() == 201).map(HttpResponse::body).toList();
        assertThat(accepted).containsOnly(accepted.get(0));
        assertSagaRanOnce(accepted.get(0));
    }

    /**
     * Ablation. The same fifty requests with the lock replaced by a pass-through, held at two gates (see
     * below) so that they genuinely overlap. The services' per-call
     * idempotency alone still gets the money right, but the saga now runs fifty times.
     */
    @Test
    void theServicesIdempotencyAloneKeepsTheMoneyRightWhenTheLockIsOffButTheSagaRunsFiftyTimes() throws Exception {
        doAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get()).when(lock).whileLocked(any(), any());
        // Two gates make the overlap certain. No run starts its authorizations until all fifty have started, so
        // every one finds the order unfinished; and no run captures until all fifty have finished authorizing, so
        // none finds a step already captured. (Without the second gate a slow duplicate can meet a captured
        // authorization, mistake it for a decline and start compensating: see the README.)
        CountDownLatch started = new CountDownLatch(REQUESTS);
        CountDownLatch authorized = new CountDownLatch(REQUESTS);
        doAnswer(invocation -> {
            if (WALLET.equals(invocation.getArgument(0))) {
                started.countDown();
                assertThat(started.await(30, TimeUnit.SECONDS)).as("all fifty runs reached step 1").isTrue();
            }
            return invocation.callRealMethod();
        }).when(gateway).authorize(any(), anyString(), anyString(), anyLong());
        doAnswer(invocation -> {
            if (WALLET.equals(invocation.getArgument(0))) {
                authorized.countDown();
                assertThat(authorized.await(30, TimeUnit.SECONDS)).as("all fifty runs finished authorizing").isTrue();
            }
            return invocation.callRealMethod();
        }).when(gateway).capture(any(), anyString(), anyString());

        List<HttpResponse<String>> responses = collect(fireSimultaneously());

        verify(lock, times(REQUESTS)).whileLocked(any(), any());
        // Nothing turned anyone away: every duplicate ran the whole saga and reports the same captured steps.
        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(201);
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        List<com.fasterxml.jackson.databind.JsonNode> bodies = new ArrayList<>();
        for (HttpResponse<String> response : responses) {
            bodies.add(json.readTree(response.body()));
        }
        System.out.printf("RESULT lock-off statuses=%s%n", bodies.stream().collect(
                java.util.stream.Collectors.groupingBy(b -> b.get("status").asText(), TreeMap::new, java.util.stream.Collectors.counting())));
        assertThat(bodies).extracting(b -> b.get("order_id").asText()).containsOnly(bodies.get(0).get("order_id").asText());
        assertThat(bodies).extracting(b -> b.get("steps").toString()).containsOnly(bodies.get(0).get("steps").toString());
        // The one thing the duplicates do get wrong: they trample each other's status writes. A slow run's
        // "now capturing" lands after a fast run's "captured", so a client can be told an order that has
        // already settled is still "capturing". It ends up captured, but not every answer says so.
        assertThat(bodies).extracting(b -> b.get("status").asText()).isSubsetOf("captured", "capturing", "authorized");

        // What per-call idempotency buys: the money moved exactly once.
        UUID orderId = soleOrder();
        assertThat(balance(jdbc, WALLET, walletAccount)).isEqualTo(80_000);
        assertThat(balance(jdbc, CARD, cardAccount)).isEqualTo(70_000);
        assertThat(authorizations(jdbc, WALLET, orderId + ":")).isEqualTo(Map.of(orderId + ":1", "CAPTURED"));
        assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "CAPTURED"));
        assertThat(orderStatus(orderId)).isEqualTo("CAPTURED");

        // What only the lock buys: the saga executed once. Without it, it executed once per request.
        verify(gateway, times(REQUESTS)).authorize(eq(WALLET), anyString(), anyString(), anyLong());
        verify(gateway, times(REQUESTS)).authorize(eq(CARD), anyString(), anyString(), anyLong());
        verify(gateway, times(REQUESTS)).capture(eq(WALLET), anyString(), anyString());
        verify(gateway, times(REQUESTS)).capture(eq(CARD), anyString(), anyString());
        assertThat(eventCounts(orderId)).containsExactlyEntriesOf(new TreeMap<>(Map.of(
                "ORDER_CREATED", 1L,
                "STEP_AUTHORIZED", 2L * REQUESTS, "ORDER_AUTHORIZED", (long) REQUESTS,
                "STEP_CAPTURED", 2L * REQUESTS, "ORDER_CAPTURED", (long) REQUESTS)));
    }

    // ---- what "ran once" means

    private void assertSagaRanOnce(String capturedBody) {
        UUID orderId = soleOrder();
        assertThat(capturedBody).contains("\"order_id\":\"ord_" + orderId + "\"");
        assertThat(orderStatus(orderId)).isEqualTo("CAPTURED");
        // One execution leaves one of each event, in order.
        assertThat(jdbc.sql("SELECT event_type FROM saga_events WHERE order_id = :id ORDER BY created_at, id")
                .param("id", orderId).query(String.class).list())
                .containsExactly("ORDER_CREATED", "STEP_AUTHORIZED", "STEP_AUTHORIZED", "ORDER_AUTHORIZED",
                        "STEP_CAPTURED", "STEP_CAPTURED", "ORDER_CAPTURED");
        // Each service was asked once per step.
        verify(gateway, times(1)).authorize(eq(WALLET), eq(orderId + ":1"), anyString(), anyLong());
        verify(gateway, times(1)).authorize(eq(CARD), eq(orderId + ":2"), anyString(), anyLong());
        verify(gateway, times(1)).capture(eq(WALLET), anyString(), anyString());
        verify(gateway, times(1)).capture(eq(CARD), anyString(), anyString());
        verify(gateway, never()).voidAuthorization(any(), anyString(), anyString());
        // And the money moved once.
        assertThat(balance(jdbc, WALLET, walletAccount)).isEqualTo(80_000);
        assertThat(balance(jdbc, CARD, cardAccount)).isEqualTo(70_000);
        assertThat(authorizations(jdbc, WALLET, orderId + ":")).isEqualTo(Map.of(orderId + ":1", "CAPTURED"));
        assertThat(authorizations(jdbc, CARD, orderId + ":")).isEqualTo(Map.of(orderId + ":2", "CAPTURED"));
    }

    private UUID soleOrder() {
        List<UUID> orders = jdbc.sql("SELECT id FROM orders WHERE idempotency_key = :key")
                .param("key", key).query(UUID.class).list();
        assertThat(orders).hasSize(1);
        return orders.get(0);
    }

    private String orderStatus(UUID orderId) {
        return jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", orderId).query(String.class).single();
    }

    private Map<String, Long> eventCounts(UUID orderId) {
        Map<String, Long> counts = new TreeMap<>();
        jdbc.sql("SELECT event_type, COUNT(*) FROM saga_events WHERE order_id = :id GROUP BY event_type")
                .param("id", orderId).query((rs, n) -> counts.put(rs.getString(1), rs.getLong(2))).list();
        return counts;
    }

    // ---- firing

    /** Starts every request on its own thread and releases them together. */
    private List<Future<HttpResponse<String>>> fireSimultaneously() throws Exception {
        HttpRequest request = orderRequest();
        CountDownLatch ready = new CountDownLatch(REQUESTS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await();
                return http.send(request, HttpResponse.BodyHandlers.ofString());
            }));
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).as("all threads ready").isTrue();
        start.countDown();
        return futures;
    }

    private static List<HttpResponse<String>> collect(List<Future<HttpResponse<String>>> futures) throws Exception {
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : futures) {
            responses.add(future.get(60, TimeUnit.SECONDS));
        }
        assertThat(responses).hasSize(REQUESTS);
        return responses;
    }

    private HttpRequest orderRequest() {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/orders"))
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }
}
