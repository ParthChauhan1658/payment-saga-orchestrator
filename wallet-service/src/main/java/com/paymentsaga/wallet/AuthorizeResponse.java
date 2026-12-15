package com.paymentsaga.wallet;

import com.fasterxml.jackson.annotation.JsonProperty;

public record AuthorizeResponse(@JsonProperty("authorization_id") String authorizationId, String status) {
}
