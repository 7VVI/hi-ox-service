package com.hiox.server.api.vo;

/**
 * 点赞点踩受理返回体。
 *
 * @param accepted 是否受理（接口 best-effort，重复轮次由唯一键幂等，恒返回 true 表示已接收）
 */
public record FeedbackAcceptedVO(boolean accepted) {
}
