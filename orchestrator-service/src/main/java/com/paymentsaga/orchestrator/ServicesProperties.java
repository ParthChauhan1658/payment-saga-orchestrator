package com.paymentsaga.orchestrator;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Where each payment-method service lives. */
@ConfigurationProperties("saga.services")
public record ServicesProperties(Service wallet, Service card) {

    public record Service(String url, Duration connectTimeout, Duration readTimeout) {
    }

    public Service of(PaymentMethod method) {
        return method == PaymentMethod.WALLET ? wallet : card;
    }
}
