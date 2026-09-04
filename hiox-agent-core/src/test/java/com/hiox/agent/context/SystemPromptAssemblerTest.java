package com.hiox.agent.context;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 系统提示词分区：静态两档顺序与冻结语义、部署变量替换、热线话术。 */
class SystemPromptAssemblerTest {

    @Test
    void staticZone_tiersInOrder_andFreeOfPerTurnContent() {
        var asm = new SystemPromptAssembler();

        String prompt = asm.assemble();

        int identity = prompt.indexOf("官方智能客服");
        int appInfo = prompt.indexOf("[应用信息]");

        assertTrue(identity >= 0 && appInfo > identity,
                "Constant(身份) → SessionStable(应用) 依次排列");
        assertTrue(prompt.contains("对用户隐藏内部来源"), "应约束模型不外露知识库/检索字眼");
        assertTrue(prompt.contains("禁止输出 [E#] 编号标记"));
        // 工具清单不进提示词：模型经请求的 tools 参数感知工具
        assertFalse(prompt.contains("[技能目录]"), "即用工具目录已移除");
        assertFalse(prompt.contains("[延迟工具目录]"), "延迟工具目录已移除");
        assertTrue(!prompt.contains("当前用户问题") && !prompt.contains("[已确认上下文]"),
                "静态区禁止出现每轮可变内容");
    }

    @Test
    void deploymentVars_substitutedAndFrozen() {
        var asm = new SystemPromptAssembler();

        String prompt = asm.assemble();

        // 默认部署变量已替换
        assertTrue(prompt.contains("你是 中海达 的官方智能客服**小达**"));
        assertTrue(prompt.contains("服务热线 400-678-6690"));
        assertFalse(prompt.contains("{{"), "变量集齐后不应残留占位符");
        assertFalse(prompt.contains("补偿上限"), "补偿上限机制已移除");
        assertFalse(prompt.contains("{{补偿上限}}"));

        // Constant 档编译一次后冻结
        assertEquals(asm.constantTier(), asm.constantTier());

        // 自定义部署变量生效（全集）
        var custom = new SystemPromptAssembler("app", "v1",
                Map.of("公司名", "海鸥测绘", "客服名", "小鸥",
                        "服务渠道", "微信", "服务热线", "400-000-0000"));
        String p2 = custom.assemble();
        assertTrue(p2.contains("你是 海鸥测绘 的官方智能客服**小鸥**"));
        assertTrue(p2.contains("在 微信 为用户服务"));
        assertTrue(p2.contains("400-000-0000"));
        assertFalse(p2.contains("{{"), "变量集齐后不应残留占位符");

        // 部分变量：缺失的保留占位符原样（缺失在提示词里可见，便于部署排查）
        var partial = new SystemPromptAssembler("app", "v1",
                Map.of("公司名", "海鸥测绘"));
        assertTrue(partial.assemble().contains("{{客服名}}"));
    }

    @Test
    void sessionStable_frozenOnceCompiled() {
        var asm = new SystemPromptAssembler("hi-ox-service", "v1");

        String first = asm.sessionStableTier();
        assertTrue(first.contains("[应用信息] 应用=hi-ox-service"));

        // 重复取用逐字节相同（进程内冻结）
        assertEquals(first, asm.sessionStableTier());
        assertFalse(first.contains("AGENTS.md"));
    }

    @Test
    void transferCanned_containsHotline_notTransferPromise() {
        var asm = new SystemPromptAssembler("app", "v1",
                Map.of("服务热线", "400-000-0000"));

        String canned = asm.transferHumanCanned();
        assertTrue(canned.contains("400-000-0000"));
        assertFalse(canned.contains("已为您转接"), "一期无人工坐席，不得承诺转接");
        assertFalse(canned.contains("{{"), "部署变量应已替换");
    }
}
