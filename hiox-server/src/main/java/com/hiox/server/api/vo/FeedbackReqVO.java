package com.hiox.server.api.vo;

/**
 * 点赞点踩请求体。
 *
 * @param rating 评分（like/dislike，可空表示撤销语义由服务端忽略处理）
 * @param turnSeq 轮次序号（来自 turn.completed 帧，对齐历史表轮次序号）
 * @param turnId  轮次 ID（与 turnSeq 双重定位，可空）
 */
public record FeedbackReqVO(String rating, Long turnSeq, String turnId) {
}
