package com.hiox.agent.context;

import com.hiox.model.chat.AgentMessage;

import java.time.Duration;
import java.util.List;

@FunctionalInterface
public interface ContextSummarizer {
    String summarize(String previous, List<AgentMessage> messages, int maxChars, Duration timeout) throws Exception;

    static ContextSummarizer extractive() {
        return (previous, messages, maxChars, timeout) ->
                CompactedContext.extractive(previous, messages, maxChars).toXml();
    }
}
