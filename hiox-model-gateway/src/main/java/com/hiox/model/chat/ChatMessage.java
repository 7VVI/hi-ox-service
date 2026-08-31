package com.hiox.model.chat;

import java.util.List;

/**
 * 统一消息表示。多模态只保留"文本 + 图片URL列表"、工具只保留
 * function calling 必需的最小字段，由各 Provider 自行翻译为协议格式。
 */
public record ChatMessage(Role role, String text, List<String> imageUrls,
                          List<ToolUse> toolUses, String toolCallId) {

    public enum Role {SYSTEM, USER, ASSISTANT, TOOL}

    /** assistant 发起的函数调用（引擎侧自造 id，保证与 tool 消息稳定配对）。 */
    public record ToolUse(String id, String name, String argsJson) {
    }

    public static ChatMessage system(String text) {
        return new ChatMessage(Role.SYSTEM, text, List.of(), List.of(), null);
    }

    public static ChatMessage user(String text) {
        return new ChatMessage(Role.USER, text, List.of(), List.of(), null);
    }

    public static ChatMessage userWithImage(String text, List<String> imageUrls) {
        return new ChatMessage(Role.USER, text, List.copyOf(imageUrls), List.of(), null);
    }

    public static ChatMessage assistant(String text) {
        return new ChatMessage(Role.ASSISTANT, text, List.of(), List.of(), null);
    }

    public static ChatMessage assistantWithTools(String text, List<ToolUse> toolUses) {
        return new ChatMessage(Role.ASSISTANT, text, List.of(), List.copyOf(toolUses), null);
    }

    /** 工具观察结果回传消息。toolCallId 必须与对应 ToolUse.id 一致。 */
    public static ChatMessage tool(String toolCallId, String observationJson) {
        return new ChatMessage(Role.TOOL, observationJson, List.of(), List.of(), toolCallId);
    }

    public String safeText() {
        return text == null ? "" : text;
    }
}
