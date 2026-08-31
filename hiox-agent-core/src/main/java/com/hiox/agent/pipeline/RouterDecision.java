package com.hiox.agent.pipeline;

/**
 * 路由决策（架构文档 §6.8）。FAST_FAQ 与 CHITCHAT 在 P0 简化并入 AGENT，
 * 由知识检索自然处理；HUMAN_FASTPATH 不经过模型直转人工。
 */
public enum RouterDecision {
    AGENT,
    HUMAN_FASTPATH
}
