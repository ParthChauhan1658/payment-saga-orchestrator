package com.paymentsaga.orchestrator;

/** The service understood the request and refused it with a 4xx. Definitive: retrying cannot help. */
public class RejectedException extends DownstreamException {

    private final int status;

    public RejectedException(int status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public int status() {
        return status;
    }

    @Override
    public String reason() {
        return "rejected";
    }

    @Override
    public boolean outcomeUnknown() {
        return false;
    }
}
