package com.paymentsaga.orchestrator;

/** An idempotency key was sent again with a different body than the request that first used it. */
public class IdempotencyKeyReusedException extends RuntimeException {
}
