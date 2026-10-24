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

    /**
     * 当前轮的用户问题（已消解指代的工作文本）。工具做检索词相关性过滤/
     * 改写时必须以它为基准——会话 history 里的都是已完成轮次，拿上一轮
     * 的问题当基准会把本轮关键词误判为臆测词。
     */
    default String currentQuery() {
        return "";
    }

    static ToolContext of(String sessionId, String turnId, SessionState session) {
        return of(sessionId, turnId, session, "");
    }

    static ToolContext of(String sessionId, String turnId, SessionState session, String currentQuery) {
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

            @Override
            public String currentQuery() {
                return currentQuery == null ? "" : currentQuery;
            }
        };
    }
}
