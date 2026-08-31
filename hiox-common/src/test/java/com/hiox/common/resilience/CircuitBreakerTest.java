package com.hiox.common.resilience;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CircuitBreakerTest {

    @Test
    void opensAfterFailureRateExceeded_thenRecoversViaHalfOpenProbe() {
        AtomicLong now = new AtomicLong(0);
        var breaker = new CircuitBreaker("test-model", 10, 5, 0.5, Duration.ofSeconds(60),
                () -> now.get());

        // 窗口内前 4 次失败仍可正常获取（样本不足判定）
        for (int i = 0; i < 4; i++) {
            assertTrue(breaker.tryAcquire());
            breaker.onFailure();
        }
        // 第 5 次：minSamples 达标且失败率 100% > 50% → 调用先被放行、结果记账后即熔断
        assertTrue(breaker.tryAcquire());
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.snapshot().toState());

        // 冷却期内全部拒绝
        now.addAndGet(Duration.ofSeconds(10).toNanos());
        assertFalse(breaker.tryAcquire());

        // 冷却期结束：放一个试探，成功则恢复 CLOSED；其余请求仍被拒
        now.addAndGet(Duration.ofSeconds(55).toNanos());
        assertTrue(breaker.tryAcquire());
        assertFalse(breaker.tryAcquire());
        breaker.onSuccess();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.snapshot().toState());
        assertTrue(breaker.tryAcquire());
    }

    @Test
    void halfOpenFailureRetrips() {
        AtomicLong now = new AtomicLong(0);
        var breaker = new CircuitBreaker("t2", 10, 2, 0.5, Duration.ofMillis(100), () -> now.get());
        assertTrue(breaker.tryAcquire());
        breaker.onFailure();
        assertTrue(breaker.tryAcquire());
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.snapshot().toState());

        now.addAndGet(150_000_000L); // 过冷却窗口
        assertTrue(breaker.tryAcquire());       // 半开试探
        breaker.onFailure();                    // 试探失败
        assertEquals(CircuitBreaker.State.OPEN, breaker.snapshot().toState());
    }
}
