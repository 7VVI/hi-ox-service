package com.hiox.agent.session;

import java.util.List;

/**
 * 一轮对话的最小快照（用于近期上下文拼装与摘要压缩）。
 *
 * @param injectedMessages 本轮发给模型的伪装 user 消息正文（session_context/tool_evidence，
 *                         XML 包裹 Markdown）。持久化以保证重放时停留在原轮次位置（append-only）；
 *                         展示路径一律使用 {@code userPreview}，不含这些 XML 内容。
 */
public record TurnSnapshot(String userPreview, String assistantDigest, long turnSeq,
                           List<String> injectedMessages) {

    public TurnSnapshot(String userPreview, String assistantDigest, long turnSeq) {
        this(userPreview, assistantDigest, turnSeq, List.of());
    }

    public TurnSnapshot {
        injectedMessages = injectedMessages == null ? List.of() : List.copyOf(injectedMessages);
    }
}