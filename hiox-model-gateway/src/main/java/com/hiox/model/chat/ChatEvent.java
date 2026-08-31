package com.hiox.model.chat;

/**
 * 模型流式输出事件。实现类要么携带增量内容，要么是终结事件。
 * ToolCallReady 在 finish_reason=tool_calls 时一次性给出完整参数
 * （聚合器已在内部把分片拼好），引擎拿到即可直接校验执行。
 */
public sealed interface ChatEvent permits
        ChatEvent.ContentDelta,
        ChatEvent.ReasoningDelta,
        ChatEvent.ToolCallReady,
        ChatEvent.Finish {

    record ContentDelta(String text) implements ChatEvent {
    }

    record ReasoningDelta(String text) implements ChatEvent {
    }

    /**
     * @param index      模型输出的第几个工具调用（并行工具）
     * @param name       工具名
     * @param argsJson   完整 JSON 参数串
     */
    record ToolCallReady(int index, String name, String argsJson) implements ChatEvent {
    }

    record Finish(FinishReason reason, Usage usage) implements ChatEvent {
    }
}
