package com.hiox.server.api.vo;

/**
 * 新建会话返回体。
 *
 * @param conversationId 会话 ID（后续消息接口以它为路径参数）
 */
public record ConversationCreateVO(String conversationId) {
}
