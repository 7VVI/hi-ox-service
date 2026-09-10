package com.hiox.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.common.spi.ExtensionPoint;

/**
 * 工具的 LLM 视角（底层）：只有"工具叫什么、参数是什么"——这是模型需要知道的
 * 信息，转译为 ToolDeclaration 随请求下发。怎么执行、串行还是并行等 Agent 循环
 * 关心的能力在子接口 {@link AgentTool} 上。
 */
public interface Tool extends ExtensionPoint {

    /** LLM 可见的规格：名称 / 说明 / JSON Schema 参数定义。 */
    ToolSpec spec();
}
