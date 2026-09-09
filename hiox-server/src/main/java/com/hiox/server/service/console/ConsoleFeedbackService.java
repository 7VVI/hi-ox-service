package com.hiox.server.service.console;

import com.hiox.common.response.PageResult;
import com.hiox.storage.mysql.vo.FeedbackRowVO;
import com.hiox.storage.mysql.vo.FeedbackStatsVO;

/**
 * 反馈效果查询服务：分页列表（含所属轮次上下文）与统计（指标卡 + 趋势）。
 */
public interface ConsoleFeedbackService {

    PageResult<FeedbackRowVO> page(String query, String rating, String startDate,
                                   String endDate, int page, int size);

    /** 统计：days 为趋势窗口天数（1..90，默认 14）。 */
    FeedbackStatsVO stats(int days);
}