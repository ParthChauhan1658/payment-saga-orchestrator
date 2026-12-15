package com.paymentsaga.orchestrator;

import java.net.http.HttpClient;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Calls the wallet and card services over HTTP. Both speak the same contract. */
@Component
public class HttpPaymentMethodGateway implements PaymentMethodGateway {

    /** One try and one retry, per the spec's non-goals: no backoff, no further attempts. */
    static final int ATTEMPTS = 2;

    private final Map<PaymentMethod, RestClient> clients = new EnumMap<>(PaymentMethod.class);

    public HttpPaymentMethodGateway(ServicesProperties services) {
        for (PaymentMethod method : PaymentMethod.values()) {
            ServicesProperties.Service service = services.of(method);
            JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                            .connectTimeout(service.connectTimeout()).build());
            factory.setReadTimeout(service.readTimeout());
            clients.put(method, RestClient.builder().baseUrl(service.url()).requestFactory(factory).build());
        }
    }

    @Override
    public AuthorizeResult authorize(PaymentMethod method, String idempotencyKey, String accountId, long amount) {
        AuthorizeResponse response = post(method, "/v1/authorize",
                Map.of("idempotency_key", idempotencyKey, "account_id", accountId, "amount", amount),
                AuthorizeResponse.class);
        return new AuthorizeResult(response.authorizationId(), response.status());
    }

    @Override
    public String capture(PaymentMethod method, String idempotencyKey, String authorizationId) {
        return post(method, "/v1/capture",
                Map.of("idempotency_key", idempotencyKey, "authorization_id", authorizationId),
                StatusResponse.class).status();
    }

    @Override
    public String voidAuthorization(PaymentMethod method, String idempotencyKey, String authorizationId) {
        return post(method, "/v1/void",
                Map.of("idempotency_key", idempotencyKey, "authorization_id", authorizationId),
                StatusResponse.class).status();
    }

    @Override
    public Optional<AuthorizeResult> findAuthorization(PaymentMethod method, String idempotencyKey) {
        try {
            AuthorizeResponse response = send(method, "/v1/authorizations/by-key",
                    client -> client.get().uri("/v1/authorizations/by-key/{key}", idempotencyKey)
                            .retrieve().body(AuthorizeResponse.class),
                    AuthorizeResponse.class);
            return Optional.of(new AuthorizeResult(response.authorizationId(), response.status()));
        } catch (RejectedException e) {
            if (e.status() == 404) {
                return Optional.empty(); // the service answered: it never created one
            }
            throw e;
        }
    }

    /**
     * Retries once on anything that says nothing about the request's fate: no connection, timeout, 5xx, an
     * unreadable reply. That is safe because the same idempotency key is sent again. A 4xx is the service
     * refusing and is not retried.
     */
    private <T> T post(PaymentMethod method, String path, Map<String, ?> body, Class<T> responseType) {
        return send(method, path, client -> client.post().uri(path).body(body).retrieve().body(responseType), responseType);
    }

    private <T> T send(PaymentMethod method, String path, Function<RestClient, T> request, Class<T> responseType) {
        RestClientException last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                T response = request.apply(clients.get(method));
                if (response != null) {
                    return response;
                }
                last = new RestClientException("empty response body");
            } catch (HttpClientErrorException e) {
                throw new RejectedException(e.getStatusCode().value(), method + " " + path + " refused: " + e.getStatusCode(), e);
            } catch (RestClientException e) {
                last = e;
            }
        }
        throw new TransportException(method + " " + path + " failed after " + ATTEMPTS + " attempts: " + last.getMessage(), last);
    }

    private record AuthorizeResponse(@JsonProperty("authorization_id") String authorizationId, String status) {
    }

    private record StatusResponse(String status) {
    }
}
