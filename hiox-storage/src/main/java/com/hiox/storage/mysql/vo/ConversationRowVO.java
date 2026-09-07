package com.hiox.storage.mysql.vo;

/** 会话列表行 VO。 */
public record ConversationRowVO(
        String id,
        String title,
        String userId,
        String channel,
        int turnCount,
        String createdAt,
        String lastActiveAt) {
}
