package com.paymentsaga.orchestrator;

import java.util.UUID;

public record OrderStep(UUID id, int sequence, PaymentMethod method, String accountId, long amount, String status,
                        String externalAuthorizationId) {

    public static final String PENDING = "PENDING";
    public static final String AUTHORIZED = "AUTHORIZED";
    public static final String CAPTURED = "CAPTURED";
    public static final String FAILED = "FAILED";
    public static final String VOIDED = "VOIDED";
}
