package com.hiox.server.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("hiox.context")
public record ContextProperties(
        @DefaultValue("2048") int outputTokens,
        @DefaultValue("1024") int safetyTokens,
        @DefaultValue("0.8") double targetRatio,
        @DefaultValue("6") int retainedTurns,
        @DefaultValue("4000") int toolInlineChars,
        @DefaultValue("800") int snipChars,
        @DefaultValue("6000") int summaryChars,
        @DefaultValue("3") int maxRecoveryAttempts,
        @DefaultValue("15s") Duration summaryTimeout,
        @DefaultValue("2048") int imageTokens,
        @DefaultValue("data/tool-results") String toolResultsDir,
        @DefaultValue("24h") Duration toolResultsTtl,
        @DefaultValue("268435456") long toolResultsMaxBytes,
        @DefaultValue("2097152") int toolResultsMaxEntryBytes) {
}
