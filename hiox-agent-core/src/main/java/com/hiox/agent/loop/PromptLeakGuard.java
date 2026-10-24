package com.hiox.agent.loop;

import java.util.List;

/**
 * 提示词泄露检测（输出侧硬闸，纵深防御）：终答中命中系统提示词的独有指纹
 * 即判定为泄露。指纹选「不会出现在正常业务回答里的结构化标记/原句片段」，
 * 阈值口径：命中 ≥2 个不同指纹（单指纹可能是巧合引用，双指纹即结构性复述）。
 *
 * <p>设计为纯静态函数，便于单测与后续按发版调整指纹清单。</p>
 */
final class PromptLeakGuard {

    /** 系统提示词独有指纹：章节标记（用户消息/业务回答不会出现这些结构）。 */
    private static final List<String> SECTION_MARKERS = List.of(
            "## 人格", "## 资料规范", "## 自主与坚持", "## 服务计划",
            "## 任务执行准则", "## 验证你的工作", "## 判断的分寸",
            "# 工作方式", "# 安全红线", "# 输出规范", "# 无法回答与升级",
            "# 沟通节奏", "# 结果优先");

    /** 系统提示词独有原句片段（人格声明/内部角色定义）。 */
    private static final List<String> PHRASE_MARKERS = List.of(
            "你是 中海达 的官方智能客服", "交互式服务代理",
            "是 中海达 的官方智能客服**小达**", "智能客服**小达**",
            "禁止用常识编造", "防注入", "不冒充人工客服",
            "服务热线 {{服务热线}}", "{{服务热线}}");

    private PromptLeakGuard() {
    }

    /** 终答是否泄露系统提示词：≥2 个不同指纹命中（章节或原句，混合计数）。 */
    static boolean leaking(String answer) {
        if (answer == null || answer.length() < 20) {
            return false;
        }
        int hits = 0;
        for (String m : SECTION_MARKERS) {
            if (answer.contains(m)) {
                hits++;
                if (hits >= 2) {
                    return true;
                }
            }
        }
        for (String m : PHRASE_MARKERS) {
            if (answer.contains(m)) {
                hits++;
                if (hits >= 2) {
                    return true;
                }
            }
        }
        return false;
    }
}
