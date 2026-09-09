package com.hiox.storage.mysql.vo;

/** 反馈效果列表行 VO（LEFT JOIN 轮次上下文：所属轮次的问题/回答摘要、会话标题，缺失为 null）。 */
public record FeedbackRowVO(
        long feedbackId,
        String conversationId,
        String conversationTitle,
        long turnSeq,
        String turnId,
        String rating,
        String userPreview,
        String assistantDigest,
        String createdAt) {
}