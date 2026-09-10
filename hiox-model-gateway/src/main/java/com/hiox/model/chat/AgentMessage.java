package com.hiox.model.chat;

import java.util.List;

/**
 * Agent 层统一消息（内部超集模型）。标准消息只有三种：USER / ASSISTANT / TOOL(结果)；
 * 在此之上加入 Agent 循环的自定义消息 —— SUMMARY（压缩摘要）、BRANCH_INFO（分支信息），
 * 它们不进对话历史语义，仅在发送时由各协议翻译层渲染成对应 provider 能理解的形态
 * （system/instructions 文本块），标准消息则逐字映射为 provider 的 message 结构。
 * 多模态只保留"文本 + 图片URL列表"、工具只保留 function calling 必需的最小字段。
 */
public record AgentMessage(Role role, String text, List<String> imageUrls,
                          List<ToolUse> toolUses, String toolCallId) {

    /** 标准三角色 + 系统注入 + Agent 自定义消息（超集部分）。 */
    public enum Role {SYSTEM, USER, ASSISTANT, TOOL, SUMMARY, BRANCH_INFO}

    /** assistant 发起的函数调用（引擎侧自造 id，保证与 tool 消息稳定配对）。 */
    public record ToolUse(String id, String name, String argsJson) {
    }

    public static AgentMessage system(String text) {
        return new AgentMessage(Role.SYSTEM, text, List.of(), List.of(), null);
    }

    public static AgentMessage user(String text) {
        return new AgentMessage(Role.USER, text, List.of(), List.of(), null);
    }

    public static AgentMessage userWithImage(String text, List<String> imageUrls) {
        return new AgentMessage(Role.USER, text, List.copyOf(imageUrls), List.of(), null);
    }

    public static AgentMessage assistant(String text) {
        return new AgentMessage(Role.ASSISTANT, text, List.of(), List.of(), null);
    }

    public static AgentMessage assistantWithTools(String text, List<ToolUse> toolUses) {
        return new AgentMessage(Role.ASSISTANT, text, List.of(), List.copyOf(toolUses), null);
    }

    /** 工具观察结果回传消息。toolCallId 必须与对应 ToolUse.id 一致。 */
    public static AgentMessage tool(String toolCallId, String observationJson) {
        return new AgentMessage(Role.TOOL, observationJson, List.of(), List.of(), toolCallId);
    }

    /** 自定义消息：历史压缩摘要（上下文裁剪后注入的前情提要）。 */
    public static AgentMessage summary(String text) {
        return new AgentMessage(Role.SUMMARY, text, List.of(), List.of(), null);
    }

    /** 自定义消息：分支信息（会话改写/岔路标记等循环内部提示）。 */
    public static AgentMessage branchInfo(String text) {
        return new AgentMessage(Role.BRANCH_INFO, text, List.of(), List.of(), null);
    }

    /** 是否为 Agent 自定义消息（非对话历史的三个标准角色）。 */
    public boolean isCustom() {
        return role == Role.SUMMARY || role == Role.BRANCH_INFO;
    }

    public String safeText() {
        return text == null ? "" : text;
    }
}
