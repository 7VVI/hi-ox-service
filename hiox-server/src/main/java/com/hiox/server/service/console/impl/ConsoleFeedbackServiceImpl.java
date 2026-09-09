package com.hiox.server.service.console.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hiox.common.response.PageResult;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import com.hiox.storage.mysql.vo.FeedbackCountVO;
import com.hiox.storage.mysql.vo.FeedbackRowVO;
import com.hiox.storage.mysql.vo.FeedbackStatsVO;
import com.hiox.storage.mysql.vo.FeedbackTrendVO;
import com.hiox.server.service.console.ConsoleFeedbackService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 反馈效果服务实现。
 * 数据库降级策略与对话审计一致：查询失败返回 unavailable/total=-1 的空结果（展示层提示），
 * 不向上抛异常——反馈统计分析是旁路功能，不允许拖垮控制台。
 */
@Service
public class ConsoleFeedbackServiceImpl implements ConsoleFeedbackService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleFeedbackServiceImpl.class);

    private final ConsoleQueryMapper consoleQuery;

    public ConsoleFeedbackServiceImpl(ConsoleQueryMapper consoleQuery) {
        this.consoleQuery = consoleQuery;
    }

    @Override
    public PageResult<FeedbackRowVO> page(String query, String rating, String startDate,
                                          String endDate, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        int safePage = Math.max(page, 1);
        String q = query == null ? "" : query.trim();
        // 仅接受 good/bad，其余视为不限（防注入）
        String r = "good".equals(rating) || "bad".equals(rating) ? rating : "";
        String sd = dateOrNull(startDate);
        String ed = dateOrNull(endDate);
        try {
            // 分页（count + LIMIT）由 MyBatis-Plus 分页插件物理执行
            Page<FeedbackRowVO> p = new Page<>(safePage, safeSize);
            IPage<FeedbackRowVO> result = consoleQuery.selectFeedbackPage(p, q, r, sd, ed);
            return PageResult.of(result.getTotal(), result.getRecords());
        } catch (Exception dbDown) {
            log.warn("[console] 反馈分页查询失败: {}", dbDown.toString());
            return PageResult.of(-1, List.of());
        }
    }

    @Override
    public FeedbackStatsVO stats(int days) {
        int safeDays = Math.min(Math.max(days, 1), 90);
        try {
            FeedbackCountVO count = consoleQuery.selectFeedbackCount();
            List<FeedbackTrendVO> filled = fillTrend(consoleQuery.selectFeedbackTrend(safeDays), safeDays);
            double goodRate = count.totalCount() <= 0 ? 0
                    : Math.round(count.goodCount() * 1000.0 / count.totalCount()) / 10.0;
            return new FeedbackStatsVO(count.totalCount(), count.goodCount(), count.badCount(),
                    goodRate, false, filled);
        } catch (Exception dbDown) {
            log.warn("[console] 反馈统计查询失败: {}", dbDown.toString());
            return new FeedbackStatsVO(-1, 0, 0, 0, true, List.of());
        }
    }

    /** 仅接受 YYYY-MM-DD，其余视为不限。 */
    private static String dateOrNull(String value) {
        if (value == null) return "";
        String v = value.trim();
        return v.matches("\\d{4}-\\d{2}-\\d{2}") ? v : "";
    }

    /** 趋势补零：从 days-1 天前到今天逐日对齐 SQL 缺行日期，保证图表连续。 */
    private static List<FeedbackTrendVO> fillTrend(List<FeedbackTrendVO> raw, int days) {
        Map<String, FeedbackTrendVO> byDay = new HashMap<>();
        for (FeedbackTrendVO t : raw) {
            byDay.put(t.day(), t);
        }
        LocalDate today = LocalDate.now();
        List<FeedbackTrendVO> filled = new ArrayList<>(days);
        for (int i = days - 1; i >= 0; i--) {
            String key = today.minusDays(i).toString();
            filled.add(byDay.getOrDefault(key, new FeedbackTrendVO(key, 0, 0)));
        }
        return filled;
    }
}