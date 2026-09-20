package com.hiox.agent.loop;

import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.session.SessionState;
import com.hiox.model.chat.AgentMessage;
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
    final List<AgentMessage> rawExchanges = new ArrayList<>();
    final java.util.Map<String, String> rawToolResults = new java.util.concurrent.ConcurrentHashMap<>();

    PreprocessContext pc;
    String effectiveQuery;
    Conversation convo;
    com.hiox.agent.context.ContextManager.Window contextWindow;
    int contextRecovery;
    ModelDescriptor usedModel;
    Usage lastUsage;
    boolean finishedByText;
    /** 本轮发给模型的注入消息（稳定前缀构建与 skill 加载时捕获），随轮持久化用于重放。 */
    List<AgentMessage> injectedContents = new ArrayList<>();
    /** Step/Span 追踪：本回合一棵 Span 树（root=turn），收尾时经 SpanSink 落库。 */
    final com.hiox.agent.trace.TurnTracer tracer = new com.hiox.agent.trace.TurnTracer();
    /** 当前模型轮 span id（工具 span 挂到它下面；回合主线程单线程推进，无需同步）。 */
    volatile String currentStepSpanId;
    /** 本次落历史的轮次序号（= 历史表 turn_seq，Span 落库按此对齐）；未落历史为 -1。 */
    volatile long spanTurnSeq = -1;

    TurnContext(SessionState state, UserInput input, ModelDescriptor defaultModel) {
        this.state = state;
        this.input = input;
        this.sid = state.id();
        this.turnId = com.hiox.common.Ids.id("t");
        this.usedModel = defaultModel;
    }
}
