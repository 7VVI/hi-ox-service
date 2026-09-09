package com.hiox.storage.mysql.vo;

/** 按日趋势点（近 N 天好评/差评计数；无反馈的日期由服务层补零保证图表连续）。 */
public record FeedbackTrendVO(String day, long good, long bad) {
}