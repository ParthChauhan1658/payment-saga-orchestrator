package com.paymentsaga.orchestrator;

/** One validated step of a new order. */
public record StepSpec(PaymentMethod method, String accountId, long amount) {
}
