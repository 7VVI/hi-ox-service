package com.hiox.agent.session;

import com.hiox.model.chat.AgentMessage;
import java.util.List;

public record TurnSnapshot(String userPreview, String assistantDigest, long turnSeq,
                           List<AgentMessage> injectedMessages, List<AgentMessage> messages) {
    public TurnSnapshot(String userPreview, String assistantDigest, long turnSeq) {
        this(userPreview, assistantDigest, turnSeq, List.of(), List.of());
    }

    public TurnSnapshot(String userPreview, String assistantDigest, long turnSeq, List<AgentMessage> injectedMessages) {
        this(userPreview, assistantDigest, turnSeq, injectedMessages, List.of());
    }

    public TurnSnapshot {
        injectedMessages = injectedMessages == null ? List.of() : List.copyOf(injectedMessages);
        messages = messages == null ? List.of() : List.copyOf(messages);
    }

    public List<AgentMessage> replay() {
        if (!messages.isEmpty()) return messages;
        var result = new java.util.ArrayList<>(injectedMessages);
        result.add(AgentMessage.user(userPreview));
        result.add(AgentMessage.assistant(assistantDigest));
        return List.copyOf(result);
    }
}
