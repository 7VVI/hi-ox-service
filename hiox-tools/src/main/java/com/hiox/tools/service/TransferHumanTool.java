package com.hiox.tools.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;
@Deprecated
/** transfer_human：声明给模型可见；实际转移动作由引擎特殊处理并播报固定话术。 */
@Capability(com.hiox.agent.tool.Tool.class)
public final class TransferHumanTool implements AgentTool {

    @Override
    public ToolSpec.Policy policy() {
        return ToolSpec.Policy.of(2000);
    }

    @Override
    public ToolSpec spec() {
        var schema = JsonSchemaBuilder.object();
        JsonSchemaBuilder.required(schema, "reason");
        JsonSchemaBuilder.property(schema, "reason", "string", "转人工原因简述");
        return new ToolSpec("transfer_human",
                "把会话连同上下文转接人工坐席。用于：用户情绪激烈、涉及投诉赔偿、"
                        + "AI 无法解决的专业问题、用户主动要求。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        // 引擎特殊处理；此处为兜底路径
        return ToolResult.text("[transfer_human] 已发起转人工。");
    }
}
