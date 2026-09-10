package com.hiox.agent.session;

import com.hiox.model.chat.AgentMessage;

import java.util.List;

/**
 * 一轮对话的最小快照（用于近期上下文拼装与摘要压缩）。
 *
 * @param injectedMessages 本轮发给模型的注入消息（会话状态 user 消息、
 *                         检索证据 assistant 存根 + tool 消息等），按发送顺序。
 *                         持久化以保证重放时停留在原轮次位置（append-only）；
 *                         展示路径一律使用 {@code userPreview}，不含这些注入内容。
 */
public record TurnSnapshot(String userPreview, String assistantDigest, long turnSeq,
                           List<AgentMessage> injectedMessages) {

    public TurnSnapshot(String userPreview, String assistantDigest, long turnSeq) {
        this(userPreview, assistantDigest, turnSeq, List.of());
    }

    public TurnSnapshot {
        injectedMessages = injectedMessages == null ? List.of() : List.copyOf(injectedMessages);
    }
}