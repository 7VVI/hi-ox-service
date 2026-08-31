package com.hiox.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 工具规格：名称、说明与 JSON Schema 参数定义，直接转译为模型可见的 ToolDeclaration。
 * policy 字段由 SandboxedToolExecutor 消费，构成执行隔离。
 */
public record ToolSpec(String name, String description, JsonNode parametersSchema, Policy policy) {

    /** 执行隔离策略：超时/并发上限/结果截断长度（架构文档 §8.3）。 */
    public record Policy(long timeoutMs, int maxConcurrent, int resultMaxChars) {
        public static Policy of(long timeoutMs) {
            return new Policy(timeoutMs, 8, 4000);
        }
    }
}
