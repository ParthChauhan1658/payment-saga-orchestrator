package com.paymentsaga.orchestrator;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Stands in front of a real payment-method service and forwards everything to it, except where a test
 * has told it to misbehave. That way a failure can be injected at one call while every other call, and
 * the service's real tables, stay genuine.
 */
final class FaultyProxy implements AutoCloseable {

    enum Fault {
        /** Accepts the connection and hangs up without reading the answer: the service never saw the request. */
        DROP_BEFORE,
        /** Forwards the request, the service applies it, then the reply is lost: the service did see it. */
        DROP_AFTER,
        /** Answers 503 without forwarding. */
        ERROR_503,
        /** Never answers within the caller's read timeout. */
        HANG
    }

    /** Faults to apply to the next requests under a path, one per request, in order; after that, forwarding. */
    private record Rule(java.util.Deque<Fault> next, Fault always) {
    }

    private record Received(String path, String body) {
    }

    private final HttpServer server;
    private final String target;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final Map<String, Rule> rules = new ConcurrentHashMap<>();
    private final List<Received> received = new CopyOnWriteArrayList<>();

    FaultyProxy(String target) throws IOException {
        this.target = target;
        this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        // Plenty of threads: HANG parks one per request.
        this.server.setExecutor(Executors.newCachedThreadPool());
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** Applies {@code fault} to the next {@code times} requests to paths starting with {@code path}. */
    void fail(String path, Fault fault, int times) {
        rules.put(path, new Rule(new java.util.concurrent.ConcurrentLinkedDeque<>(java.util.Collections.nCopies(times, fault)), null));
    }

    /** Applies the given faults to the next requests, one each in order, then forwards normally. */
    void failInSequence(String path, Fault... faults) {
        rules.put(path, new Rule(new java.util.concurrent.ConcurrentLinkedDeque<>(List.of(faults)), null));
    }

    void failAlways(String path, Fault fault) {
        rules.put(path, new Rule(new java.util.concurrent.ConcurrentLinkedDeque<>(), fault));
    }

    /** Bodies of every request that reached the proxy under {@code path}, faulted or not. */
    List<String> requests(String path) {
        return received.stream().filter(r -> r.path().startsWith(path)).map(Received::body).toList();
    }

    void reset() {
        rules.clear();
        received.clear();
    }

    private Fault faultFor(String path) {
        return rules.entrySet().stream().filter(rule -> path.startsWith(rule.getKey())).findFirst().map(rule -> {
            Fault queued = rule.getValue().next().poll();
            return queued != null ? queued : rule.getValue().always();
        }).orElse(null);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] body = exchange.getRequestBody().readAllBytes();
        received.add(new Received(path, new String(body, StandardCharsets.UTF_8)));

        Fault fault = faultFor(path);
        if (fault == Fault.DROP_BEFORE) {
            exchange.close();
            return;
        }
        if (fault == Fault.ERROR_503) {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
            return;
        }
        if (fault == Fault.HANG) {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
            return;
        }

        HttpResponse<byte[]> real;
        try {
            HttpRequest.Builder forward = HttpRequest.newBuilder(URI.create(target + exchange.getRequestURI().getRawPath()));
            if ("GET".equals(exchange.getRequestMethod())) {
                forward.GET();
            } else {
                forward.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
            }
            real = client.send(forward.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exchange.close();
            return;
        }
        if (fault == Fault.DROP_AFTER) {
            exchange.close();
            return;
        }
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(real.statusCode(), real.body().length);
        exchange.getResponseBody().write(real.body());
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
