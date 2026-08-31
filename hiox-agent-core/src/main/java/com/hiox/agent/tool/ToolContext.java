package com.hiox.agent.tool;

import com.hiox.agent.session.SessionState;

/**
 * 工具运行时上下文。工具通过它读写槽位（例如 ask_clarify 记录 pendingTopic），
 * 但拿不到引擎 internals —— 防止工具逆向控制回合循环。
 */
public interface ToolContext {

    String sessionId();

    String turnId();

    SessionState session();

    static ToolContext of(String sessionId, String turnId, SessionState session) {
        return new ToolContext() {
            @Override
            public String sessionId() {
                return sessionId;
            }

            @Override
            public String turnId() {
                return turnId;
            }

            @Override
            public SessionState session() {
                return session;
            }
        };
    }
}
