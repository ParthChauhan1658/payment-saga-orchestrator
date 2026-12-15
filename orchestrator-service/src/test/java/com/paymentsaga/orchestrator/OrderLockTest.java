package com.paymentsaga.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Runs against real Redis. */
@SpringBootTest(properties = "spring.config.name=orchestrator-service,orchestrator-service-test")
class OrderLockTest {

    @Autowired
    OrderLock lock;

    @Autowired
    StringRedisTemplate redis;

    final UUID orderId = UUID.randomUUID();
    final String redisKey = OrderLock.redisKey(orderId);

    @AfterEach
    void cleanUp() {
        redis.delete(redisKey);
    }

    @Test
    void holdsAnExpiringKeyOnlyWhileTheActionRuns() {
        String result = lock.whileLocked(orderId, () -> {
            assertThat(redis.getExpire(redisKey, TimeUnit.MILLISECONDS)).isBetween(1L, 60_000L);
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(redis.hasKey(redisKey)).isFalse();
    }

    @Test
    void refusesASecondHolderAndLeavesTheFirstOnesLockAlone() {
        lock.whileLocked(orderId, () -> {
            assertThatThrownBy(() -> lock.whileLocked(orderId, () -> "second"))
                    .isInstanceOf(OrderInProgressException.class);
            assertThat(redis.hasKey(redisKey)).isTrue();
            return "first";
        });
    }

    @Test
    void differentOrdersDoNotBlockEachOther() {
        assertThat(lock.whileLocked(orderId, () -> lock.whileLocked(UUID.randomUUID(), () -> "both"))).isEqualTo("both");
    }

    @Test
    void releasesWhenTheActionThrows() {
        assertThatThrownBy(() -> lock.whileLocked(orderId, () -> {
            throw new IllegalStateException("boom");
        })).hasMessage("boom");

        assertThat(redis.hasKey(redisKey)).isFalse();
    }

    @Test
    void canBeTakenAgainOnceReleased() {
        lock.whileLocked(orderId, () -> "first");
        assertThat(lock.whileLocked(orderId, () -> "second")).isEqualTo("second");
    }

    @Test
    void doesNotDeleteALockThatSomeoneElseNowOwns() {
        lock.whileLocked(orderId, () -> {
            // As if ours had expired and another run had taken its place.
            redis.opsForValue().set(redisKey, "someone-else");
            return "late";
        });

        assertThat(redis.opsForValue().get(redisKey)).isEqualTo("someone-else");
    }

    @Test
    void ofManySimultaneousRunsExactlyOneHoldsTheLock() throws Exception {
        int runs = 20;
        ExecutorService executor = Executors.newFixedThreadPool(runs);
        try {
            CountDownLatch ready = new CountDownLatch(runs);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch refused = new CountDownLatch(runs - 1);
            AtomicInteger inside = new AtomicInteger();
            AtomicInteger maxInside = new AtomicInteger();
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < runs; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        return lock.whileLocked(orderId, () -> {
                            maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                            try {
                                // Stay inside until every other run has tried and been turned away.
                                assertThat(refused.await(10, TimeUnit.SECONDS)).as("the others were all refused").isTrue();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            inside.decrementAndGet();
                            return "ran";
                        });
                    } catch (OrderInProgressException e) {
                        refused.countDown();
                        return "refused";
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> future : futures) {
                outcomes.add(future.get(30, TimeUnit.SECONDS));
            }

            assertThat(outcomes.stream().filter("ran"::equals).count()).isEqualTo(1);
            assertThat(outcomes.stream().filter("refused"::equals).count()).isEqualTo(runs - 1);
            assertThat(maxInside.get()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }
}
