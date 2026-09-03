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
import static org.junit.jupiter.api.Assertions.assertFalse;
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

        int identity = prompt.indexOf("官方智能客服");
        int appInfo = prompt.indexOf("[应用信息]");
        int skills = prompt.indexOf("[技能目录]");
        int deferred = prompt.indexOf("[延迟工具目录]");

        assertTrue(identity >= 0 && appInfo > identity && skills > appInfo,
                "Constant(身份) → SessionStable(应用/技能) 依次排列");
        assertTrue(deferred > skills, "MidConversation 档在 SessionStable 之后");
        assertTrue(prompt.contains("deep_report：生成深度分析报告"), "延迟工具目录应列出全部延迟工具");
        assertTrue(prompt.contains("对用户隐藏内部来源"), "应约束模型不外露知识库/检索字眼");
        assertTrue(prompt.contains("禁止输出 [E#] 编号标记"));
        assertTrue(!prompt.contains("当前用户问题") && !prompt.contains("[已确认上下文]"),
                "静态区禁止出现每轮可变内容");
    }

    @Test
    void deploymentVars_substitutedAndFrozen() {
        var tools = new ToolRegistry();
        var asm = new SystemPromptAssembler(tools);

        String prompt = asm.assemble();

        // 默认部署变量已替换
        assertTrue(prompt.contains("你是 中海达 的官方智能客服「小达」"));
        assertTrue(prompt.contains("服务热线 400-XXX-XXXX"));
        assertFalse(prompt.contains("{{"), "变量集齐后不应残留占位符");
        assertFalse(prompt.contains("补偿上限"), "补偿上限机制已移除");
        assertFalse(prompt.contains("{{补偿上限}}"));

        // Constant 档编译一次后冻结
        assertEquals(asm.constantTier(), asm.constantTier());

        // 自定义部署变量生效（全集）
        var custom = new SystemPromptAssembler(tools, "app", "v1",
                java.util.Map.of("公司名", "海鸥测绘", "客服名", "小鸥",
                        "服务渠道", "微信", "服务热线", "400-000-0000"));
        String p2 = custom.assemble();
        assertTrue(p2.contains("你是 海鸥测绘 的官方智能客服「小鸥」"));
        assertTrue(p2.contains("在 微信 为用户服务"));
        assertTrue(p2.contains("400-000-0000"));
        assertFalse(p2.contains("{{"), "变量集齐后不应残留占位符");

        // 部分变量：缺失的保留占位符原样（缺失在提示词里可见，便于部署排查）
        var partial = new SystemPromptAssembler(tools, "app", "v1",
                java.util.Map.of("公司名", "海鸥测绘"));
        assertTrue(partial.assemble().contains("{{客服名}}"));
    }

    @Test
    void sessionStable_frozenOnceCompiled() {
        var tools = new ToolRegistry();
        tools.register(new DummyTool("product_catalog", "查询测绘设备目录"));
        var asm = new SystemPromptAssembler(tools, "hi-ox-service", "v1");

        String first = asm.sessionStableTier();
        assertTrue(first.contains("[应用信息] 应用=hi-ox-service"));
        assertTrue(first.contains("product_catalog"));

        // 重复取用逐字节相同（进程内冻结）；AGENTS.md 小节已移除
        assertEquals(first, asm.sessionStableTier());
        assertFalse(first.contains("AGENTS.md"));
    }

    @Test
    void transferCanned_containsHotline_notTransferPromise() {
        var tools = new ToolRegistry();
        var asm = new SystemPromptAssembler(tools, "app", "v1",
                java.util.Map.of("服务热线", "400-000-0000"));

        String canned = asm.transferHumanCanned();
        assertTrue(canned.contains("400-000-0000"));
        assertFalse(canned.contains("已为您转接"), "一期无人工坐席，不得承诺转接");
        assertFalse(canned.contains("{{"), "部署变量应已替换");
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