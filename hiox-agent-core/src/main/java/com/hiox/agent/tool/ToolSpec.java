package com.hiox.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 工具规格：名称、说明与 JSON Schema 参数定义，直接转译为模型可见的 ToolDeclaration。
 * policy 字段由 SandboxedToolExecutor 消费，构成执行隔离。
 */
public record ToolSpec(String name, String description, JsonNode parametersSchema, Policy policy) {

    /**
     * 执行隔离策略：超时/并发上限/结果截断长度（架构文档 §8.3）。
     *
     * @param parallelSafe true = 只读查询类工具，同轮多个该类调用可并发执行
     *                     （TurnEngine 并行编排依据）；有副作用的工具必须为 false
     */
    public record Policy(long timeoutMs, int maxConcurrent, int resultMaxChars, boolean parallelSafe) {

        public Policy(long timeoutMs, int maxConcurrent, int resultMaxChars) {
            this(timeoutMs, maxConcurrent, resultMaxChars, false);
        }

        public static Policy of(long timeoutMs) {
            return new Policy(timeoutMs, 8, 4000);
        }

        /** 只读查询类工具：无副作用，可与同轮其他 parallelSafe 工具并发执行。 */
        public static Policy parallel(long timeoutMs, int maxConcurrent, int resultMaxChars) {
            return new Policy(timeoutMs, maxConcurrent, resultMaxChars, true);
        }
    }
}