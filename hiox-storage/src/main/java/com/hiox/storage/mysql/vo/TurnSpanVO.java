package com.hiox.storage.mysql.vo;

/**
 * 追踪 Span 视图对象（后台「追踪」页按 turn_seq 分组还原成树）。
 * meta 为 JSON 文本（模型名/token 用量/工具参数摘要/错误信息），前端按需解析展示。
 */
public record TurnSpanVO(
        String spanId,
        long turnSeq,
        String parentSpanId,
        String name,
        String kind,
        long durationMs,
        String status,
        String meta) {
}
