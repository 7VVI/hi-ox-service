package com.hiox.agent.context;

import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.Tool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 系统提示词分区：静态三档顺序与冻结语义、延迟目录恒定。 */
class SystemPromptAssemblerTest {

    @Capability(com.hiox.agent.tool.Tool.class)
    static class DummyTool implements Tool {
        private final String name;
        private final String desc;

        DummyTool(String name, String desc) {
            this.name = name;
            this.desc = desc;
        }

        @Override
        public ToolSpec spec() {
            var schema = JsonSchemaBuilder.object();
            JsonSchemaBuilder.property(schema, "q", "string", "参数");
            return new ToolSpec(name, desc, schema, ToolSpec.Policy.of(1000));
        }

        @Override
        public ToolResult execute(ToolContext ctx, JsonNode args) {
            return ToolResult.text("ok");
        }
    }

    @TempDir
    Path tmp;

    @Test
    void staticZone_tiersInOrder_andFreeOfPerTurnContent() {
        var tools = new ToolRegistry();
        tools.register(new DummyTool("product_catalog", "查询测绘设备目录"));
        tools.registerDeferred(new DummyTool("deep_report", "生成深度分析报告"));
        var asm = new SystemPromptAssembler(tools);

        String prompt = asm.assemble();

        int identity = prompt.indexOf("智能客服助理");
        int appInfo = prompt.indexOf("[应用信息]");
        int skills = prompt.indexOf("[技能目录]");
        int deferred = prompt.indexOf("[延迟工具目录]");

        assertTrue(identity >= 0 && appInfo > identity && skills > appInfo,
                "Constant(身份) → SessionStable(应用/技能) 依次排列");
        assertTrue(deferred > skills, "MidConversation 档在 SessionStable 之后");
        assertTrue(prompt.contains("deep_report：生成深度分析报告"), "延迟工具目录应列出全部延迟工具");
        assertTrue(!prompt.contains("当前用户问题") && !prompt.contains("[已确认上下文]"),
                "静态区禁止出现每轮可变内容");
    }

    @Test
    void sessionStable_frozenOnceCompiled_evenIfAgentsMdChanges() throws Exception {
        Path agents = tmp.resolve("AGENTS.md");
        Files.writeString(agents, "回答永远使用敬语。");
        var tools = new ToolRegistry();
        var asm = new SystemPromptAssembler(tools, agents, "hi-ox-service", "v1");

        String first = asm.sessionStableTier();
        assertTrue(first.contains("回答永远使用敬语。"));

        // 发"会话中途"修改 AGENTS.md：已冻结的档不允许变化
        Files.writeString(agents, "改成别的约定。");
        assertEquals(first, asm.sessionStableTier(), "会话内 SessionStable 档禁止变化");
    }

    @Test
    void deferredCatalog_stableAcrossCalls_andAbsentWhenEmpty() {
        var tools = new ToolRegistry();
        var asm = new SystemPromptAssembler(tools);
        assertEquals("", asm.midConversationTier(), "无延迟工具时目录缺席");

        tools.registerDeferred(new DummyTool("report_a", "报告A"));
        tools.registerDeferred(new DummyTool("report_b", "报告B"));
        String before = asm.midConversationTier();

        // 模拟 reveal 前后多次取用：目录文本不删减、不重排
        assertEquals(before, asm.midConversationTier());
        assertTrue(before.indexOf("report_a") < before.indexOf("report_b"), "注册序即展示序");

        // 延迟工具不进请求的 tools 数组
        assertTrue(tools.declarations().stream().noneMatch(d -> d.name().equals("report_a")));
        assertEquals(2, tools.deferredDeclarations().size());
    }
}