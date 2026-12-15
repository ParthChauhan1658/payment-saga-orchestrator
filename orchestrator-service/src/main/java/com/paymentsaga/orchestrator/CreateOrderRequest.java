package com.paymentsaga.orchestrator;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

public record CreateOrderRequest(
        @JsonProperty("total_amount") Long totalAmount,
        String currency,
        List<Step> steps) {

    public record Step(
            @JsonProperty("payment_method") String paymentMethod,
            Long amount,
            @JsonProperty("account_id") String accountId) {
    }
}
