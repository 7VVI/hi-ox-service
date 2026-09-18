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

    public static ContextPolicy defaults(int inputTokenBudget) {
        return new ContextPolicy(inputTokenBudget, 2048, 1024, 0.8, 3,
                4000, 800, 2400, 3, Duration.ofSeconds(5), 2048);
    }
}
