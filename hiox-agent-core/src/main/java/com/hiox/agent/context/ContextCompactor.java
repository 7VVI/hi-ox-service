package com.hiox.agent.context;

import com.hiox.model.chat.AgentMessage;

import java.util.List;

public interface ContextCompactor {
    String name();

    ContextFrame compact(ContextFrame frame, Support support);

    interface Support {
        ContextPolicy policy();
        boolean fits(ContextFrame frame);
        String summarize(String previous, List<AgentMessage> messages);
    }
}
