package com.paymentsaga.wallet;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Body of both {@code /v1/capture} and {@code /v1/void}. */
public record OperationRequest(
        @JsonProperty("idempotency_key") String idempotencyKey,
        @JsonProperty("authorization_id") String authorizationId) {
}
