package com.paymentsaga.orchestrator;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Pays one order across its chain of payment methods, in sequence, with deferred capture: nothing is
 * captured until every step has authorized. If any step cannot authorize, every step already
 * authorized is voided in reverse order and the order ends COMPENSATED.
 *
 */
@Service
public class SagaOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(SagaOrchestrator.class);

    private final OrderRepository orders;
    private final PaymentMethodGateway gateway;

    public SagaOrchestrator(OrderRepository orders, PaymentMethodGateway gateway) {
        this.orders = orders;
        this.gateway = gateway;
    }

    /**
     * @throws CompensationIncompleteException if a step failed and a hold could not be released
     * @throws CaptureIncompleteException if every step authorized but a capture could not be completed
     */
    public SagaResult run(Order order) {
        orders.transition(order.id(), Order.AUTHORIZING, null);

        for (OrderStep step : order.steps()) {
            String failure = authorize(order, step);
            if (failure != null) {
                return compensate(order, step, failure);
            }
        }
        orders.transition(order.id(), Order.AUTHORIZED, "ORDER_AUTHORIZED");

        // Every step holds its funds. Only now does anything settle.
        capture(order);
        return orders.resultOf(orders.load(order.id()));
    }

    /** @return null if the step authorized, else why it did not: {@code declined}, {@code rejected} or {@code unavailable} */
    private String authorize(Order order, OrderStep step) {
        PaymentMethodGateway.AuthorizeResult result;
        try {
            result = gateway.authorize(step.method(), authorizeKey(order, step), step.accountId(), step.amount());
        } catch (TransportException e) {
            log.warn("order {} step {}: authorize got no answer: {}", order.id(), step.sequence(), e.getMessage());
            return resolveLostAuthorize(order, step, e);
        } catch (DownstreamException e) {
            log.warn("order {} step {}: authorize refused: {}", order.id(), step.sequence(), e.getMessage());
            orders.stepFailed(step, order.id(), e.reason(), e.outcomeUnknown(), String.valueOf(e.getMessage()));
            return e.reason();
        }
        return settle(order, step, result);
    }

    /**
     * What an authorize answer means for the step. The key is the same on every run of an order, so besides
     * AUTHORIZED and FAILED an answer can be CAPTURED or VOIDED, which only another run of this same order can
     * have caused. That is not a decline: it says someone else is further along.
     *
     * @return null if the step may be treated as authorized, else why it failed
     * @throws OrderInProgressException if another run has already voided the step, because it is compensating
     */
    private String settle(Order order, OrderStep step, PaymentMethodGateway.AuthorizeResult result) {
        switch (result.status()) {
            case OrderStep.AUTHORIZED:
                orders.stepAuthorized(step, order.id(), result.authorizationId());
                return null;
            case "FAILED":
                orders.stepFailed(step, order.id(), "declined", false, "authorization FAILED");
                return "declined";
            case OrderStep.CAPTURED:
                // Another run has authorized and captured this step already. Carry on: this run's own captures
                // of it will replay, and compensating a settled step would be wrong (and impossible).
                log.warn("order {} step {}: already captured by another run", order.id(), step.sequence());
                orders.stepAdopted(step, order.id(), result.authorizationId(), OrderStep.CAPTURED);
                return null;
            case OrderStep.VOIDED:
                // Another run has failed this order and is voiding it. Joining in, or authorizing further steps,
                // would fight it. Step aside; the client's retry gets the finished result.
                log.warn("order {} step {}: already voided by another run, standing down", order.id(), step.sequence());
                orders.event(order.id(), "CONCURRENT_RUN_DETECTED", Map.of(
                        "sequence", step.sequence(), "observed_status", OrderStep.VOIDED));
                throw new OrderInProgressException();
            default:
                orders.stepFailed(step, order.id(), "rejected", false, "unexpected authorization status " + result.status());
                return "rejected";
        }
    }

    /**
     * Both attempts at authorizing got no answer, so there is no authorization id, yet the service may have
     * placed the hold on an attempt whose reply was lost. Ask it, by the key the attempts carried. A found hold
     * is recorded on the step and so voided with the rest; only if the service cannot be asked either does the
     * outcome stay unknown, which is the one case in which a hold can be left behind unseen.
     *
     * <p>A timeout can still race: a request that is slow rather than lost may be applied after this lookup
     * says "none". That window cannot be closed from the caller's side.
     */
    private String resolveLostAuthorize(Order order, OrderStep step, TransportException failure) {
        java.util.Optional<PaymentMethodGateway.AuthorizeResult> found;
        try {
            found = gateway.findAuthorization(step.method(), authorizeKey(order, step));
        } catch (DownstreamException lookupFailure) {
            log.error("order {} step {}: could not learn whether the hold exists, it may remain: {}",
                    order.id(), step.sequence(), lookupFailure.getMessage());
            orders.stepFailed(step, order.id(), failure.reason(), true,
                    failure.getMessage() + "; lookup failed: " + lookupFailure.getMessage());
            return failure.reason();
        }
        if (found.isEmpty()) {
            orders.stepFailed(step, order.id(), failure.reason(), false, "not_applied", failure.getMessage());
            return failure.reason();
        }
        PaymentMethodGateway.AuthorizeResult result = found.get();
        if (OrderStep.AUTHORIZED.equals(result.status())) {
            orders.stepFailedWithHold(step, order.id(), result.authorizationId(), failure.getMessage());
            return failure.reason();
        }
        if ("FAILED".equals(result.status())) {
            orders.stepFailed(step, order.id(), "declined", false, "declined", failure.getMessage());
            return "declined";
        }
        // CAPTURED or VOIDED: another run of this order got there first; same reading as for a direct answer.
        return settle(order, step, result);
    }

    /** Voids every authorized step, last first. Keeps going past a failed void so as few holds as possible remain. */
    private SagaResult compensate(Order order, OrderStep failed, String reason) {
        orders.transition(order.id(), Order.FAILED, "ORDER_FAILED", Map.of(
                "status", Order.FAILED, "failed_step", failed.sequence(), "reason", reason));
        orders.transition(order.id(), Order.COMPENSATING, "ORDER_COMPENSATING");

        List<OrderStep> toVoid = new ArrayList<>(orders.load(order.id()).steps().stream()
                .filter(step -> OrderStep.AUTHORIZED.equals(step.status())).toList());
        java.util.Collections.reverse(toVoid);

        boolean complete = true;
        for (OrderStep step : toVoid) {
            try {
                String status = gateway.voidAuthorization(step.method(), voidKey(order, step), step.externalAuthorizationId());
                if (!OrderStep.VOIDED.equals(status)) {
                    throw new IllegalStateException("service answered " + status + " to a void");
                }
                orders.stepVoided(step, order.id());
            } catch (DownstreamException | IllegalStateException e) {
                complete = false;
                log.error("order {} step {}: void failed, the hold remains: {}", order.id(), step.sequence(), e.getMessage());
                orders.event(order.id(), "STEP_VOID_FAILED", Map.of(
                        "sequence", step.sequence(), "payment_method", step.method().name(),
                        "authorization_id", step.externalAuthorizationId(), "detail", String.valueOf(e.getMessage())));
            }
        }
        if (!complete) {
            orders.event(order.id(), "COMPENSATION_FAILED", Map.of("status", Order.COMPENSATING));
            throw new CompensationIncompleteException(order.id());
        }
        orders.transition(order.id(), Order.COMPENSATED, "ORDER_COMPENSATED");
        return orders.resultOf(orders.load(order.id()));
    }

    private void capture(Order order) {
        orders.transition(order.id(), Order.CAPTURING, null);
        for (OrderStep step : orders.load(order.id()).steps()) {
            try {
                String status = gateway.capture(step.method(), captureKey(order, step), step.externalAuthorizationId());
                if (!OrderStep.CAPTURED.equals(status)) {
                    throw new IllegalStateException("service answered " + status + " to a capture");
                }
            } catch (DownstreamException | IllegalStateException e) {
                // Earlier steps are already settled and cannot be voided, so stop here and leave the rest held.
                log.error("order {} step {}: capture failed: {}", order.id(), step.sequence(), e.getMessage());
                orders.event(order.id(), "CAPTURE_FAILED", Map.of(
                        "sequence", step.sequence(), "payment_method", step.method().name(),
                        "authorization_id", step.externalAuthorizationId(), "detail", String.valueOf(e.getMessage())));
                throw new CaptureIncompleteException(order.id());
            }
            orders.stepCaptured(step, order.id());
        }
        orders.transition(order.id(), Order.CAPTURED, "ORDER_CAPTURED");
    }

    /** The key the spec fixes for authorize; a retried authorize of the same step is therefore a no-op. */
    static String authorizeKey(Order order, OrderStep step) {
        return order.id() + ":" + step.sequence();
    }

    static String captureKey(Order order, OrderStep step) {
        return order.id() + ":" + step.sequence() + ":capture";
    }

    static String voidKey(Order order, OrderStep step) {
        return order.id() + ":" + step.sequence() + ":void";
    }
}
