package com.paymentsaga.wallet;

import com.fasterxml.jackson.annotation.JsonProperty;

public record AuthorizeRequest(
        @JsonProperty("idempotency_key") String idempotencyKey,
        @JsonProperty("account_id") String accountId,
        Long amount) {
}
