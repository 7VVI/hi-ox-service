package com.hiox.tools.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.AgentTool;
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
public final class AskClarifyTool implements AgentTool {

    @Override
    public ToolSpec.Policy policy() {
        return ToolSpec.Policy.of(1000);
    }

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
        optionsProp.put("description",
                "2-4个候选项；只列具体、互斥的选项，禁止添加\"其他/不确定\"类兜底项"
                        + "（澄清界面自带自由输入行，兜底项与之重复）");
        optionsProp.set("items", items);

        JsonSchemaBuilder.property(schema, "question", "string", "要向用户确认的问题");
        return new ToolSpec("ask_clarify",
                "当用户问题含糊、无法定位具体产品或故障环节时，向用户发出选择题式澄清；"
                        + "选项渲染为编号列表并自带自由输入行，最多追问两轮。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        // 正常流程不会到达这里（引擎在执行前拦截 ask_clarify）
        return ToolResult.text("[ask_clarify] 已请求澄清。");
    }
}
