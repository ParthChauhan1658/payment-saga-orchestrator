package com.paymentsaga.orchestrator;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis lock on an order id, so that two runs of the saga never work the same order at once.
 *
 * <p>It stops duplicate orchestration, not duplicate effects: every call to a payment-method service
 * is idempotent by key, which is what keeps money right if Redis cannot be reached and the saga goes
 * ahead without the lock.
 */
@Component
public class OrderLock {

    private static final Logger log = LoggerFactory.getLogger(OrderLock.class);

    // Compare and delete in one step: a holder that outlived its TTL must not delete the next one's lock.
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('get', KEYS[1]) == ARGV[1] then
                return redis.call('del', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final Duration ttl;

    public OrderLock(StringRedisTemplate redis, @Value("${saga.lock.ttl:60s}") Duration ttl) {
        this.redis = redis;
        this.ttl = ttl;
    }

    static String redisKey(UUID orderId) {
        return "saga:order:" + orderId + ":lock";
    }

    /**
     * Runs {@code action} while holding the lock for {@code orderId}.
     *
     * @throws OrderInProgressException if someone else holds it
     */
    public <T> T whileLocked(UUID orderId, Supplier<T> action) {
        String redisKey = redisKey(orderId);
        String token = UUID.randomUUID().toString();
        acquire(redisKey, token);
        try {
            return action.get();
        } finally {
            // Attempted even if acquiring failed: the SET may have landed and only its reply been lost.
            release(redisKey, token);
        }
    }

    private void acquire(String redisKey, String token) {
        try {
            if (Boolean.FALSE.equals(redis.opsForValue().setIfAbsent(redisKey, token, ttl))) {
                throw new OrderInProgressException();
            }
        } catch (DataAccessException e) {
            log.warn("Redis unavailable, running the saga without the order lock: {}", e.getMessage());
        }
    }

    /** Never throws: the saga may already have moved money, and its result must reach the client. */
    private void release(String redisKey, String token) {
        try {
            redis.execute(RELEASE, List.of(redisKey), token);
        } catch (DataAccessException e) {
            log.warn("Could not release an order lock; it expires after {}: {}", ttl, e.getMessage());
        }
    }
}
