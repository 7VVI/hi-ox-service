package com.hiox.agent.loop;

import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.session.SessionState;
import com.hiox.model.chat.ChatMessage;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;

import java.util.ArrayList;
import java.util.List;

/**
 * 单回合执行上下文：贯穿 prepare → AGENT 循环 → 收尾，
 * 引擎与各阶段执行器（工具轮/skill/澄清/输出定稿）共享的可变载体。
 */
final class TurnContext {

    final SessionState state;
    final UserInput input;
    final String sid;
    final String turnId;
    final long startNanos = System.nanoTime();
    final StringBuilder answer = new StringBuilder();

    PreprocessContext pc;
    String effectiveQuery;
    Conversation convo;
    ModelDescriptor usedModel;
    Usage lastUsage;
    boolean finishedByText;
    /** 本轮发给模型的注入消息（稳定前缀构建与 skill 加载时捕获），随轮持久化用于重放。 */
    List<ChatMessage> injectedContents = new ArrayList<>();

    TurnContext(SessionState state, UserInput input, ModelDescriptor defaultModel) {
        this.state = state;
        this.input = input;
        this.sid = state.id();
        this.turnId = com.hiox.common.Ids.id("t");
        this.usedModel = defaultModel;
    }
}
