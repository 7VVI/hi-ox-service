package com.hiox.agent.context;

import com.hiox.model.chat.AgentMessage;

import java.time.Duration;
import java.util.List;

@FunctionalInterface
public interface ContextSummarizer {
    String summarize(String previous, List<AgentMessage> messages, int maxChars, Duration timeout) throws Exception;

    static ContextSummarizer extractive() {
        return (previous, messages, maxChars, timeout) -> {
            var text = new StringBuilder();
            if (!previous.isBlank()) text.append(ContextText.snip(previous, maxChars / 2)).append('\n');
            int perMessage = Math.max(80, maxChars / Math.max(1, messages.size()));
            for (var message : messages) {
                text.append(message.role()).append(": ")
                        .append(ContextText.snip(message.safeText(), perMessage)).append('\n');
                for (var tool : message.toolUses()) {
                    text.append("已调用 ").append(tool.name()).append(" id=").append(tool.id())
                            .append(" 参数=").append(ContextText.snip(tool.argsJson(), 180)).append('\n');
                }
            }
            return ContextText.snip(text.toString(), maxChars);
        };
    }
}
