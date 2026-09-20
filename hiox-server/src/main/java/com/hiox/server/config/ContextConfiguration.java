package com.hiox.server.config;

import com.hiox.agent.context.ContextCompactor;
import com.hiox.agent.context.ContextCompactors;
import com.hiox.agent.context.ContextManager;
import com.hiox.agent.context.ContextPolicy;
import com.hiox.agent.context.ContextSummarizer;
import com.hiox.agent.context.FileToolResultStore;
import com.hiox.agent.context.ToolResultStore;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.server.service.support.LlmContextSummarizer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Configuration
@EnableConfigurationProperties(ContextProperties.class)
@org.springframework.context.annotation.Import(ContextArchiveConfiguration.class)
public class ContextConfiguration {
    @Bean
    public ContextPolicy contextPolicy(ContextProperties properties,
                                       @Value("${hiox.turn.input-token-budget:24000}") int inputBudget) {
        return new ContextPolicy(inputBudget, properties.outputTokens(), properties.safetyTokens(),
                properties.targetRatio(), properties.retainedTurns(), properties.toolInlineChars(),
                properties.snipChars(), properties.summaryChars(), properties.maxRecoveryAttempts(),
                properties.summaryTimeout(), properties.imageTokens());
    }

    @Bean
    @ConditionalOnMissingBean(ToolResultStore.class)
    public ToolResultStore toolResultStore(ContextProperties properties) {
        return new FileToolResultStore(Path.of(properties.toolResultsDir()), properties.toolResultsTtl(),
                properties.toolResultsMaxBytes(), properties.toolResultsMaxEntryBytes());
    }

    @Bean
    @ConditionalOnMissingBean(ContextSummarizer.class)
    public ContextSummarizer contextSummarizer(ChatModelClient model) {
        return new LlmContextSummarizer(model);
    }

    @Bean
    public ContextManager contextManager(ContextPolicy policy, ToolResultStore results,
                                         ContextSummarizer summarizer, ObjectProvider<ContextCompactor> extensions,
                                         com.hiox.agent.context.archive.ContextArchive archive,
                                         com.hiox.agent.context.ContextTokenCounter tokenCounter) {
        List<ContextCompactor> stages = new ArrayList<>(extensions.orderedStream().toList());
        stages.addAll(ContextCompactors.defaults());
        return new ContextManager(policy, results, summarizer, stages, archive, tokenCounter);
    }

    @Bean
    public ResultCleanup contextResultCleanup(ToolResultStore results) {
        return new ResultCleanup(results);
    }

    public record ResultCleanup(ToolResultStore results) {
        @Scheduled(fixedDelayString = "${hiox.context.cleanup-interval-ms:60000}")
        public void cleanup() {
            results.cleanup();
        }
    }
}
