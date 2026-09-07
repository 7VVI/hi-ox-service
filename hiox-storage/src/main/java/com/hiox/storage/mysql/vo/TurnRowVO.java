package com.hiox.storage.mysql.vo;

/** 单轮问答行 VO（审计详情的消息/轮次 Tab 共用）。 */
public record TurnRowVO(int turnSeq, String userPreview, String assistantDigest, String createdAt) {
}
