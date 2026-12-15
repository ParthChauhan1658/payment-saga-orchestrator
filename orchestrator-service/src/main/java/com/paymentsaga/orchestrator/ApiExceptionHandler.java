package com.paymentsaga.orchestrator;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Errors are returned as {@code {"error": "<code>"}}. */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler({InvalidRequestException.class, HttpMessageNotReadableException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidRequest() {
        return Map.of("error", "invalid_request");
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public Map<String, String> idempotencyKeyReused() {
        return Map.of("error", "idempotency_key_reused_with_different_params");
    }

    /** Another run holds this order's lock. Same convention as payment-ledger-api. */
    @ExceptionHandler(OrderInProgressException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> requestInProgress() {
        return Map.of("error", "request_in_progress");
    }

    /** Funds are still held at a payment method: an operational problem, not a client error. */
    @ExceptionHandler(CompensationIncompleteException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, String> compensationIncomplete(CompensationIncompleteException e) {
        return Map.of("error", "compensation_incomplete", "order_id", "ord_" + e.orderId(), "status", "compensating");
    }

    /** Part of the order settled and the rest could not: the order needs finishing, not retrying from scratch. */
    @ExceptionHandler(CaptureIncompleteException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public Map<String, String> captureIncomplete(CaptureIncompleteException e) {
        return Map.of("error", "capture_incomplete", "order_id", "ord_" + e.orderId(), "status", "capturing");
    }
}
