package com.paymentsaga.orchestrator;

/**
 * The service could not be reached, timed out, answered 5xx or sent something unreadable, on every
 * attempt. What happened at the service is unknown: the request may or may not have been applied.
 */
public class TransportException extends DownstreamException {

    public TransportException(String message, Throwable cause) {
        super(message, cause);
    }

    @Override
    public String reason() {
        return "unavailable";
    }

    @Override
    public boolean outcomeUnknown() {
        return true;
    }
}
