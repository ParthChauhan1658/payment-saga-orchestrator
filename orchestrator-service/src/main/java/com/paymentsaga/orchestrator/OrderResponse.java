package com.paymentsaga.orchestrator;

import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record OrderResponse(
        @JsonProperty("order_id") String orderId,
        String status,
        @JsonProperty("failed_step") Integer failedStep,
        @JsonProperty("failure_reason") String failureReason,
        @JsonProperty("total_amount") long totalAmount,
        String currency,
        List<Step> steps) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Step(
            int sequence,
            @JsonProperty("payment_method") String paymentMethod,
            @JsonProperty("account_id") String accountId,
            long amount,
            String status,
            @JsonProperty("authorization_id") String authorizationId) {
    }

    public static OrderResponse of(SagaResult result) {
        Order order = result.order();
        return new OrderResponse("ord_" + order.id(), order.status().toLowerCase(Locale.ROOT),
                result.failedSequence(), result.failureReason(), order.totalAmount(),
                order.currency(),
                order.steps().stream().map(step -> new Step(step.sequence(),
                        step.method().name().toLowerCase(Locale.ROOT), step.accountId(), step.amount(),
                        step.status().toLowerCase(Locale.ROOT), step.externalAuthorizationId())).toList());
    }
}
