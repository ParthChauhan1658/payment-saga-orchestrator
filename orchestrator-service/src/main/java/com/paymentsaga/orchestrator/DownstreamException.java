package com.paymentsaga.orchestrator;

/**
 * A payment-method call did not produce a usable answer. Either kind makes the saga compensate.
 *
 * @see TransportException
 * @see RejectedException
 */
public abstract class DownstreamException extends RuntimeException {

    protected DownstreamException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Short code for saga events and responses. */
    public abstract String reason();

    /** True if the call may have taken effect at the service even though it failed here. */
    public abstract boolean outcomeUnknown();
}
