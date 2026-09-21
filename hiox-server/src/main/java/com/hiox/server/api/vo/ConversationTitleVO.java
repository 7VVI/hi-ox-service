package com.hiox.server.api.vo;

/**
 * 会话标题返回体。
 *
 * @param title 会话标题（首个 turn 后由 LLM 异步总结；未生成前为首条消息截断兜底，永不为 null）
 */
public record ConversationTitleVO(String title) {
}
