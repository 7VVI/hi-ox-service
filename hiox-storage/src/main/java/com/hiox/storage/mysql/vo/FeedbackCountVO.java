package com.hiox.storage.mysql.vo;

/** 反馈计数行（全量指标：总数/好评/差评）。 */
public record FeedbackCountVO(long totalCount, long goodCount, long badCount) {
}