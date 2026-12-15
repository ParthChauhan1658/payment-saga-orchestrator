package com.paymentsaga.orchestrator;

import java.util.UUID;

/**
 * Compensation could not void every authorized step. Some customer funds are still held and the order
 * stays COMPENSATING until an operator or a later recovery job finishes it.
 */
public class CompensationIncompleteException extends RuntimeException {

    private final UUID orderId;

    public CompensationIncompleteException(UUID orderId) {
        super("compensation of order " + orderId + " is incomplete");
        this.orderId = orderId;
    }

    public UUID orderId() {
        return orderId;
    }
}
