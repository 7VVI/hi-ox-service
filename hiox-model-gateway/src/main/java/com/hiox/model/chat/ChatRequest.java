package com.hiox.model.chat;

import java.util.List;

/**
 * 一次模型流式调用请求。上游（ContextAssembler）已保证输入不超预算；
 * 网关不做二次裁剪，只负责可靠地把请求送达某个可用模型。
 */
public record ChatRequest(
        List<ChatMessage> messages,
        List<ToolDeclaration> tools,
        Double temperature,
        Integer maxTokens) {

    public static ChatRequest of(List<ChatMessage> messages, List<ToolDeclaration> tools) {
        return new ChatRequest(List.copyOf(messages), tools == null ? List.of() : List.copyOf(tools), 0.3d, 2048);
    }

    public boolean hasTools() {
        return tools != null && !tools.isEmpty();
    }
}
