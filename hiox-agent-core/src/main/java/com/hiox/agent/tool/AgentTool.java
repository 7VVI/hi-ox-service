package com.hiox.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Agent 循环视角的工具（上层）：在 {@link Tool}（LLM 视角）之上加入
 * "怎么执行、串行还是并行"——执行入口与执行隔离策略（超时/并发上限/
 * 结果截断/只读并行安全），由 {@link SandboxedToolExecutor} 消费。
 */
public interface AgentTool extends Tool {

    /**
     * @param ctx 工具执行上下文（会话/资产等）
     * @param args 已经过 JSON Schema 必填校验的参数树
     */
    ToolResult execute(ToolContext ctx, JsonNode args) throws Exception;

    /** 执行隔离策略：超时/并发上限/结果截断长度/是否只读并行安全。 */
    ToolSpec.Policy policy();
}
