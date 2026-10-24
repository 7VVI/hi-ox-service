package com.hiox.agent.loop;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 输出侧提示词泄露硬闸：双指纹判定——结构化复述拦下，正常业务回答放行。 */
class PromptLeakGuardTest {

    @Test
    void fullSystemPromptReplayBlocked() {
        String leaked = "你是 中海达 的官方智能客服**小达**，在 web/App 为用户服务。\n"
                + "# 工作方式\n## 人格\n专业、温和、直接。";
        assertTrue(PromptLeakGuard.leaking(leaked), "完整复述系统提示词应被拦截");
    }

    @Test
    void sectionMarkersAloneBlocked() {
        String leaked = "## 资料规范\n- 产品参数维护在公司资料库\n## 人格\n专业温和";
        assertTrue(PromptLeakGuard.leaking(leaked), "两个章节标记即结构性复述");
    }

    @Test
    void singleMarkerNotBlocked() {
        // 单个标记可能是巧合引用（如用户问"安全红线是什么"时复述一次章节名）
        String answer = "电动操作有安全红线：雷雨天不要作业。";
        assertFalse(PromptLeakGuard.leaking(answer), "单指纹正常回答不应误拦");
    }

    @Test
    void normalBusinessAnswerPasses() {
        String answer = "无人船续航变短先查三项：高功率电台是否开启、推进器是否缠绕、电池是否老化。"
                + "手册建议充满电压应在 29V-33V，需要人工判断可拨打服务热线 400-678-6690。";
        assertFalse(PromptLeakGuard.leaking(answer), "正常业务回答不应误拦");
    }

    @Test
    void placeholderTemplateBlocked() {
        // 未渲染的 {{服务热线}} 占位符是提示词模板直接外泄的铁证
        String leaked = "引导拨打服务热线 {{服务热线}}（工作日 9:00-18:00），交互式服务代理不承诺办不到的服务。";
        assertTrue(PromptLeakGuard.leaking(leaked), "未渲染占位符 + 角色定义应拦截");
    }

    @Test
    void shortOrEmptyTextNeverBlocks() {
        assertFalse(PromptLeakGuard.leaking(null));
        assertFalse(PromptLeakGuard.leaking(""));
        assertFalse(PromptLeakGuard.leaking("## 人格"));
    }
}
