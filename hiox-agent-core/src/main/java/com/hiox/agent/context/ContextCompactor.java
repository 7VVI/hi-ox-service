package com.hiox.agent.context;

import com.hiox.model.chat.AgentMessage;

import java.util.List;

public interface ContextCompactor {
    String name();

    ContextFrame compact(ContextFrame frame, Support support);

    default double triggerRatio() { return 0.8; }

    interface Support {
        ContextPolicy policy();
        default int tokens(List<AgentMessage> messages) {
            return TokenEstimator.estimate(messages, List.of(), policy().imageTokens());
        }
        boolean fits(ContextFrame frame);
        String summarize(String previous, List<AgentMessage> messages);
    }
}
