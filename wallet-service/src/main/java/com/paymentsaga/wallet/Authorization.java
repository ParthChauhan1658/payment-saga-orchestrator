package com.paymentsaga.wallet;

import java.util.UUID;

public record Authorization(UUID id, UUID accountId, long amount, String status) {

    public static final String AUTHORIZED = "AUTHORIZED";
    public static final String CAPTURED = "CAPTURED";
    public static final String VOIDED = "VOIDED";
    public static final String FAILED = "FAILED";
}
