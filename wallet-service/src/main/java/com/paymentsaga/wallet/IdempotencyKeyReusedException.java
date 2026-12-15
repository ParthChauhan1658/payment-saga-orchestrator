package com.paymentsaga.wallet;

/** An idempotency key was sent again with different parameters than the request that first used it. */
public class IdempotencyKeyReusedException extends RuntimeException {
}
