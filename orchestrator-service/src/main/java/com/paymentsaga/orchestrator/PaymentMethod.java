package com.paymentsaga.orchestrator;

import java.util.Locale;

/** The services a step can be charged to. */
public enum PaymentMethod {
    WALLET, CARD;

    public static PaymentMethod parse(String value) {
        if (value == null) {
            throw new InvalidRequestException("payment_method is required");
        }
        try {
            return valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("payment_method must be wallet or card");
        }
    }
}
