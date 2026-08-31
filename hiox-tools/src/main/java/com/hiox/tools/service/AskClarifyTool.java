package com.hiox.tools.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.Tool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;

/**
 * ask_clarify（R11）：主动澄清。引擎对该工具名做特殊路由——
 * 不进沙箱执行，而是解析参数发 ClarifyRequested 事件并挂起回合等待用户点选。
 * 此处的 execute 仅作为"引擎未识别时的安全兜底"，正常运行时不会被调用。
 */
@Capability(com.hiox.agent.tool.Tool.class)
public final class AskClarifyTool implements Tool {

    @Override
    public ToolSpec spec() {
        var schema = JsonSchemaBuilder.object();
        JsonSchemaBuilder.required(schema, "question", "options");

        // options[].{id,label,hint}
        var items = JsonSchemaBuilder.object();
        var itemProps = items.withObjectProperty("properties");
        itemProps.putObject("id").put("type", "string");
        itemProps.putObject("label").put("type", "string");
        itemProps.putObject("hint").put("type", "string");

        var optionsProp = schema.withObjectProperty("properties").putObject("options");
        optionsProp.put("type", "array");
        optionsProp.put("description", "2-4个候选项");
        optionsProp.set("items", items);

        JsonSchemaBuilder.property(schema, "question", "string", "要向用户确认的问题");
        return new ToolSpec("ask_clarify",
                "当用户问题含糊、无法定位具体产品或故障环节时，向用户发出选择题式澄清；"
                        + "系统会把选项渲染为按钮，最多追问两轮。",
                schema, ToolSpec.Policy.of(1000));
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        // 正常流程不会到达这里（引擎在执行前拦截 ask_clarify）
        return ToolResult.text("[ask_clarify] 已请求澄清。");
    }
}
