package com.hiox.storage.mysql.vo;

import java.util.List;

/**
 * 反馈效果统计 VO：指标卡（总数/好评/差评/好评率）+ 趋势图数据。
 * dbDown 时 unavailable=true 且计数为 -1（降级展示，不拖垮控制台）。
 */
public record FeedbackStatsVO(long total, long good, long bad, double goodRate,
                              boolean unavailable, List<FeedbackTrendVO> trend) {
}