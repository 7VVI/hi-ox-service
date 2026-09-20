package com.hiox.agent.context;

import java.time.Duration;

public record ContextPolicy(int inputTokenBudget, int outputTokens, int safetyTokens,
                            double targetRatio, int retainedTurns, int toolInlineChars,
                            int snipChars, int summaryChars, int maxRecoveryAttempts,
                            Duration summaryTimeout, int imageTokens) {
    public ContextPolicy {
        if (inputTokenBudget < 1 || outputTokens < 1 || safetyTokens < 0
                || targetRatio <= 0 || targetRatio >= 1 || retainedTurns < 1
                || toolInlineChars < 256 || snipChars < 128 || summaryChars < 256
                || maxRecoveryAttempts < 0 || maxRecoveryAttempts > 6
                || summaryTimeout == null || summaryTimeout.isNegative() || summaryTimeout.isZero()
                || imageTokens < 1) {
            throw new IllegalArgumentException("Invalid context policy");
        }
    }

    public int maintenanceTurns() {
        return Math.max(12, retainedTurns * 2);
    }

    public int keepRecentTokens() {
        return Math.max(256, (int) (inputTokenBudget * targetRatio * 0.5));
    }

    public static ContextPolicy defaults(int inputTokenBudget) {
        return new ContextPolicy(inputTokenBudget, 2048, 1024, 0.8, 6,
                4000, 800, 6000, 3, Duration.ofSeconds(15), 2048);
    }
}
