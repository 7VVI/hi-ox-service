package com.hiox.agent.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;

/**
 * skill（渐进披露第二层入口）：加载某个技能的完整操作指引。
 *
 * <p>模型读到目录元数据后自主触发；引擎会特殊处理本调用——工具结果只返回
 * "正在启动 Skill" 占位符，技能正文以伪装 user 消息追加进上下文
 * （见 TurnEngine）。此 execute() 仅为沙箱兜底路径。</p>
 */
@Capability(com.hiox.agent.tool.Tool.class)
public final class SkillTool implements AgentTool {

    private final SkillRegistry skills;

    public SkillTool(SkillRegistry skills) {
        this.skills = skills;
    }

    @Override
    public ToolSpec.Policy policy() {
        return ToolSpec.Policy.of(2000);
    }

    @Override
    public ToolSpec spec() {
        var schema = JsonSchemaBuilder.object();
        JsonSchemaBuilder.required(schema, "name");
        JsonSchemaBuilder.property(schema, "name", "string",
                "要加载的技能名（必须是可用技能目录中列出的名称）");
        return new ToolSpec("skill",
                "加载专业技能的完整操作指引。当目录中某技能的适用条件与当前任务匹配时调用；"
                        + "加载后严格按指引处理任务。简单问候、单点参数查询无需加载任何技能。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        // 引擎特殊处理；此处为兜底路径
        return ToolResult.text("正在启动 Skill: " + args.path("name").asText(""));
    }
}