package com.hiox.agent.session;

/** 一轮对话的最小快照（用于近期上下文拼装与摘要压缩）。 */
public record TurnSnapshot(String userPreview, String assistantDigest, long turnSeq) {
}
