package com.hiox.agent.context;

import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ToolDeclaration;
import java.util.List;

@FunctionalInterface
public interface ContextTokenCounter {
    int count(List<AgentMessage> messages, List<ToolDeclaration> tools, int imageTokens);

    static ContextTokenCounter estimated() {
        return TokenEstimator::estimate;
    }
}
