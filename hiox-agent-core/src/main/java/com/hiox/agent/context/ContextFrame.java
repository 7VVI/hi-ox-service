package com.hiox.agent.context;

import com.hiox.model.chat.AgentMessage;

import java.util.ArrayList;
import java.util.List;

public record ContextFrame(List<AgentMessage> prefix, List<List<AgentMessage>> history,
                           String summary, List<AgentMessage> prelude,
                           AgentMessage query, List<AgentMessage> exchanges) {
    public ContextFrame {
        prefix = List.copyOf(prefix);
        history = history.stream().map(List::copyOf).toList();
        prelude = List.copyOf(prelude);
        exchanges = List.copyOf(exchanges);
    }

    public List<AgentMessage> messages() {
        var result = new ArrayList<>(prefix);
        if (!summary.isBlank()) result.add(ContextText.compactedMemory(summary));
        history.forEach(result::addAll);
        result.addAll(prelude);
        result.add(query);
        result.addAll(exchanges);
        return List.copyOf(result);
    }

    public ContextFrame append(List<AgentMessage> appended) {
        var next = new ArrayList<>(exchanges);
        next.addAll(appended);
        return new ContextFrame(prefix, history, summary, prelude, query, next);
    }
}
