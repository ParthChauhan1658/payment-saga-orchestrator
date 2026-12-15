package com.paymentsaga.orchestrator;

/**
 * How a saga ended: CAPTURED, or COMPENSATED with the step that stopped it.
 *
 * @param failedSequence the sequence number of the step that failed; null when the order was captured
 * @param failureReason {@code declined} (the service said no), {@code rejected} (a 4xx) or {@code unavailable}
 */
public record SagaResult(Order order, Integer failedSequence, String failureReason) {

    public boolean captured() {
        return failedSequence == null;
    }
}
