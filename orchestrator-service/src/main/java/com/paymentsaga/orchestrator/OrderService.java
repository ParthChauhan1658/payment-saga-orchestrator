package com.paymentsaga.orchestrator;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

/**
 * Places an order at most once per idempotency key, the way payment-ledger-api's charge endpoint does.
 *
 * <ul>
 *   <li>New key: the order is created, then the saga runs under the order's lock.
 *   <li>Known key, order finished: the recorded result is returned. No lock, no saga, no service calls.
 *   <li>Known key, order unfinished: the lock decides. If another run holds it, this request is turned away
 *       with 409; if not, the order is picked up where its state allows.
 *   <li>Known key, different body: refused.
 * </ul>
 *
 * The UNIQUE constraint on the key is what makes "at most one order" true; the lock is what makes "at most
 * one run of the saga at a time" true.
 */
@Service
public class OrderService {

    private final OrderRepository orders;
    private final SagaOrchestrator saga;
    private final OrderLock lock;

    public OrderService(OrderRepository orders, SagaOrchestrator saga, OrderLock lock) {
        this.orders = orders;
        this.saga = saga;
        this.lock = lock;
    }

    /**
     * @throws IdempotencyKeyReusedException if the key belongs to an order made from a different request
     * @throws OrderInProgressException if another run holds the order's lock
     * @throws CompensationIncompleteException if the order is stuck mid-compensation
     * @throws CaptureIncompleteException if the order is stuck mid-capture
     */
    public SagaResult place(String key, String requestHash, long totalAmount, String currency, List<StepSpec> steps) {
        Order order = orders.findByKey(key)
                .or(() -> orders.create(key, requestHash, totalAmount, currency, steps))
                // Lost the race to create it: the winner has committed by now, so its row is visible.
                .or(() -> orders.findByKey(key))
                .orElseThrow(() -> new IllegalStateException("idempotency key is taken but has no order"));
        if (!order.requestHash().equals(requestHash)) {
            throw new IdempotencyKeyReusedException();
        }
        if (order.finished()) {
            return orders.resultOf(order);
        }
        return lock.whileLocked(order.id(), () -> runUnderLock(order.id()));
    }

    /** Reads the order afresh: it may have finished, or been started, since the caller looked. */
    private SagaResult runUnderLock(UUID orderId) {
        Order current = orders.load(orderId);
        return switch (current.status()) {
            case Order.CAPTURED, Order.COMPENSATED -> orders.resultOf(current);
            // Never started, or started and not finished by a run that is gone. Every call the saga makes is
            // idempotent by key, so going through the steps again picks up where it stopped.
            case Order.INITIATED, Order.AUTHORIZING -> saga.run(current);
            // Past the point where starting over is safe, and nobody holds the lock: an earlier run stopped here.
            case Order.AUTHORIZED, Order.CAPTURING -> throw new CaptureIncompleteException(orderId);
            default -> throw new CompensationIncompleteException(orderId); // FAILED, COMPENSATING
        };
    }
}
