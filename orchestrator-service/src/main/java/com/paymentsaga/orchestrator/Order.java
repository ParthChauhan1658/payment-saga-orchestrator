package com.paymentsaga.orchestrator;

import java.util.List;
import java.util.UUID;

public record Order(UUID id, String idempotencyKey, String requestHash, long totalAmount, String currency, String status,
                    List<OrderStep> steps) {

    public static final String INITIATED = "INITIATED";
    public static final String AUTHORIZING = "AUTHORIZING";
    public static final String AUTHORIZED = "AUTHORIZED";
    public static final String CAPTURING = "CAPTURING";
    public static final String CAPTURED = "CAPTURED";
    public static final String FAILED = "FAILED";
    public static final String COMPENSATING = "COMPENSATING";
    public static final String COMPENSATED = "COMPENSATED";

    /** True once the saga has said its last word: nothing will touch the order again. */
    public boolean finished() {
        return CAPTURED.equals(status) || COMPENSATED.equals(status);
    }
}
