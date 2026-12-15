package com.paymentsaga.orchestrator;

import java.util.UUID;

/**
 * A capture failed after every step had authorized. Steps already captured cannot be undone (there are
 * no refunds), so the order stays CAPTURING with its remaining steps AUTHORIZED, to be finished later.
 */
public class CaptureIncompleteException extends RuntimeException {

    private final UUID orderId;

    public CaptureIncompleteException(UUID orderId) {
        super("capture of order " + orderId + " is incomplete");
        this.orderId = orderId;
    }

    public UUID orderId() {
        return orderId;
    }
}
