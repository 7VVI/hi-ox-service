package com.hiox.common.resilience;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 滑动窗口熔断器（模型网关、联网搜索、ASR 共用）。
 * CLOSED --失败率超阈值--> OPEN --openDuration 后放一次试探--> HALF_OPEN
 *   ^                                        |
 *   +----------- 试探成功 -------------------+
 */
public final class CircuitBreaker {

    public enum State {CLOSED, OPEN, HALF_OPEN}

    private final String name;
    private final int windowSize;
    private final int minSamples;
    private final double failureRateThreshold;
    private final long openMillis;
    private final Clock clock;

    private final Deque<Boolean> outcomes = new ArrayDeque<>();
    private State state = State.CLOSED;
    private boolean probeInFlight = false;
    private long lastStateChangedAt;

    public CircuitBreaker(String name) {
        this(name, 20, 10, 0.5d, Duration.ofSeconds(60));
    }

    public CircuitBreaker(String name, int windowSize, int minSamples,
                          double failureRateThreshold, Duration openDuration) {
        this(name, windowSize, minSamples, failureRateThreshold, openDuration, System::nanoTime);
    }

    CircuitBreaker(String name, int windowSize, int minSamples, double failureRateThreshold,
                   Duration openDuration, Clock clock) {
        this.name = name;
        this.windowSize = Math.max(4, windowSize);
        this.minSamples = Math.min(minSamples, this.windowSize);
        this.failureRateThreshold = failureRateThreshold;
        this.openMillis = openDuration.toMillis();
        this.clock = clock;
        this.lastStateChangedAt = clock.nanoTime();
    }

    /** 是否允许本次调用通过。OPEN 时直接拒绝；HALF_OPEN 仅放行一个试探请求。 */
    public synchronized boolean tryAcquire() {
        long now = clock.nanoTime();
        if (state == State.OPEN) {
            if (now - lastStateChangedAt < openMillis * 1_000_000L) {
                return false;
            }
            if (probeInFlight) {
                return false; // 已有试探在途，其余继续拒绝
            }
            state = State.HALF_OPEN;
            probeInFlight = true;
            lastStateChangedAt = now;
            return true;
        }
        if (state == State.HALF_OPEN) {
            return false; // 其他并发请求在试探结果出来前一律拒绝（快速失败）
        }
        return true; // CLOSED 直接放行
    }

    public synchronized void onSuccess() {
        if (state == State.HALF_OPEN) {
            resetToClosed();
        } else {
            record(false);
        }
    }

    public synchronized void onFailure() {
        if (state == State.HALF_OPEN) {
            trip();
        } else {
            record(true);
        }
    }

    private void record(boolean failure) {
        outcomes.addLast(failure);
        while (outcomes.size() > windowSize) {
            outcomes.removeFirst();
        }
        long failures = outcomes.stream().filter(b -> b).count();
        if (outcomes.size() >= minSamples && (double) failures / outcomes.size() > failureRateThreshold) {
            trip();
        }
    }

    private void trip() {
        state = State.OPEN;
        probeInFlight = false;
        lastStateChangedAt = clock.nanoTime();
        outcomes.clear();
    }

    private void resetToClosed() {
        state = State.CLOSED;
        probeInFlight = false;
        outcomes.clear();
        lastStateChangedAt = clock.nanoTime();
    }

    public synchronized State currentState() {
        return state;
    }

    public synchronized Snapshot snapshot() {
        long failures = outcomes.stream().filter(Boolean::booleanValue).count();
        long remainingOpenMs = state == State.OPEN ? Math.max(0, openMillis - elapsedMs(lastStateChangedAt)) : 0;
        return new Snapshot(name, state.name(), outcomes.size(), failures, remainingOpenMs);
    }

    private long elapsedMs(long fromNanos) {
        return (clock.nanoTime() - fromNanos) / 1_000_000L;
    }

    public interface Clock {
        long nanoTime();
    }

    public record Snapshot(String name, String state, int samples, long failures, long openRemainingMs) {

        public State toState() {
            return State.valueOf(state);
        }
    }
}
