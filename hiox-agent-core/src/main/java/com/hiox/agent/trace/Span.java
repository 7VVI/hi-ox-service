package com.hiox.agent.trace;

import java.util.Map;

/**
 * 可观测性追踪单元：一个 Turn 对应一棵 Span 树（root=turn，子节点=Step）。
 * 概念对齐（Turn / Step / Message / Span / Session）：
 * - Turn：用户↔Agent 一次完整交互；边界由用户驱动（Agent 给出最终回复即结束），
 *   与内部复杂度无关（1 次还是 20 次 LLM 调用都是同一 Turn）；
 * - Step：Agent 内部的单次动作（llm.call / tool.execute / clarify / transfer…）；
 * - Span：Step 的可观测投影，带父子关系、耗时、状态与元数据（模型名/token 用量/
 *   工具参数摘要/错误信息），持久化后按 Turn 重放成树。
 */
public record Span(
        String spanId,
        String parentId,
        String name,
        String kind,
        long startNanos,
        long durationMs,
        String status,
        Map<String, Object> meta) {

    public static Span of(String spanId, String parentId, String name, String kind,
                          long startNanos, long durationMs, String status,
                          Map<String, Object> meta) {
        return new Span(spanId, parentId, name, kind, startNanos, durationMs, status,
                meta == null ? Map.of() : Map.copyOf(meta));
    }
}
