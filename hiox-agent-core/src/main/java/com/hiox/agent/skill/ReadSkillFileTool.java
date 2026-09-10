package com.hiox.agent.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;

import java.nio.file.Path;

/**
 * read_skill_file（渐进披露第三层）：读取技能正文里引用的细则子文档。
 * 路径被限制在对应技能目录内（防穿越），超长截断。
 */
@Capability(com.hiox.agent.tool.Tool.class)
public final class ReadSkillFileTool implements AgentTool {

    private static final int MAX_CHARS = 4000;

    private final SkillRegistry skills;

    public ReadSkillFileTool(SkillRegistry skills) {
        this.skills = skills;
    }

    @Override
    public ToolSpec.Policy policy() {
        return ToolSpec.Policy.parallel(3000, 4, 4000);
    }

    @Override
    public ToolSpec spec() {
        var schema = JsonSchemaBuilder.object();
        JsonSchemaBuilder.required(schema, "skill", "path");
        JsonSchemaBuilder.property(schema, "skill", "string", "技能名");
        JsonSchemaBuilder.property(schema, "path", "string",
                "技能目录内的相对路径，如 reference/faq.md");
        return new ToolSpec("read_skill_file",
                "读取技能正文里引用的细则子文档（相对技能目录的路径）。仅在技能指引"
                        + "明确要求深入某个子文档时调用。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String skill = args.path("skill").asText("");
        String path = args.path("path").asText("");
        Path file = skills.resolveFile(skill, path);
        if (file == null) {
            return ToolResult.text("[read_skill_file] 文件不存在或不在技能目录内："
                    + skill + "/" + path);
        }
        try {
            String content = java.nio.file.Files.readString(file);
            String out = content.length() > MAX_CHARS
                    ? content.substring(0, MAX_CHARS) + "…[结果过长已截断]" : content;
            return ToolResult.text("[" + skill + "/" + path + "]\n" + out);
        } catch (Exception e) {
            return ToolResult.text("[read_skill_file] 读取失败：" + e.getMessage());
        }
    }
}