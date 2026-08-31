package com.hiox.common.resilience;

import java.util.random.RandomGenerator;

/**
 * 指数退避 + 抖动：200ms → 600ms → 1.8s ...（±30%），防止重试风暴。
 */
public final class Backoff {

    private Backoff() {
    }

    public static long delayMs(int attempt /*从1开始*/, long baseMs, double multiplier, double jitterRatio,
                               RandomGenerator rnd) {
        double raw = baseMs * Math.pow(multiplier, Math.max(0, attempt - 1));
        double jitter = 1.0 + (rnd.nextDouble() * 2 - 1) * jitterRatio;
        return Math.max(0, (long) (raw * jitter));
    }

    public static long defaultDelayMs(int attempt, RandomGenerator rnd) {
        return delayMs(attempt, 200L, 3.0d, 0.3d, rnd);
    }
}
