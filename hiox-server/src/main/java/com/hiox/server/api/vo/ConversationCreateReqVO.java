package com.hiox.server.api.vo;

/**
 * 新建会话请求体。
 *
 * @param userId  用户标识（网关注入或匿名兜底，空时由服务端回落 anonymous）
 * @param channel 渠道标识（web/app/miniprogram 等，可空）
 */
public record ConversationCreateReqVO(String userId, String channel) {
}
