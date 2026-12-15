package com.paymentsaga.orchestrator;

/**
 * The orchestrator's view of a payment-method service. Every call is idempotent at the service, which
 * is what makes retrying one after a lost response safe.
 *
 * <p>A declined authorization is an answer, not a failure: it comes back as a result with status FAILED.
 * Failures to get an answer are {@link TransportException} (retried once first) and {@link RejectedException}.
 */
public interface PaymentMethodGateway {

    /** @return the authorization's id and its status as the service reports it (AUTHORIZED or FAILED) */
    AuthorizeResult authorize(PaymentMethod method, String idempotencyKey, String accountId, long amount)
            throws DownstreamException;

    /** @return the status the service reports (CAPTURED) */
    String capture(PaymentMethod method, String idempotencyKey, String authorizationId) throws DownstreamException;

    /** @return the status the service reports (VOIDED) */
    String voidAuthorization(PaymentMethod method, String idempotencyKey, String authorizationId)
            throws DownstreamException;

    /**
     * Asks the service what became of an authorize call with this key: the way to learn the fate of one
     * whose reply never arrived.
     *
     * @return the authorization, or empty if the service never created one for the key
     */
    java.util.Optional<AuthorizeResult> findAuthorization(PaymentMethod method, String idempotencyKey)
            throws DownstreamException;

    record AuthorizeResult(String authorizationId, String status) {
    }
}
