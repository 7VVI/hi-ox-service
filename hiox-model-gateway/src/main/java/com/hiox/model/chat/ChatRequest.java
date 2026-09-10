package com.hiox.model.chat;

import java.util.List;
import java.util.Map;

/**
 * 一次模型流式调用请求。上游（ContextAssembler）已保证输入不超预算；
 * 网关不做二次裁剪，只负责可靠地把请求送达某个可用模型。
 *
 * @param thinkingOverride 思考参数按调用覆盖：null 时使用供应商配置（thinking）；
 *                         非 null 时完全替代之（如标题生成传 {thinking:{type:disabled}} 关闭思考）
 */
public record ChatRequest(
        List<AgentMessage> messages,
        List<ToolDeclaration> tools,
        Double temperature,
        Integer maxTokens,
        Map<String, Object> thinkingOverride) {

    public ChatRequest(List<AgentMessage> messages, List<ToolDeclaration> tools,
                       Double temperature, Integer maxTokens) {
        this(messages, tools, temperature, maxTokens, null);
    }

    public ChatRequest {
        messages = List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public static ChatRequest of(List<AgentMessage> messages, List<ToolDeclaration> tools) {
        return new ChatRequest(messages, tools, 0.3d, 2048);
    }

    public boolean hasTools() {
        return tools != null && !tools.isEmpty();
    }
}