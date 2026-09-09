package com.hiox.server.api.console;

import com.hiox.common.response.PageResult;
import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.storage.mysql.vo.FeedbackRowVO;
import com.hiox.storage.mysql.vo.FeedbackStatsVO;
import com.hiox.server.service.console.ConsoleFeedbackService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 反馈效果接口：分页列表（含所属轮次上下文）/ 统计（指标卡 + 趋势图）。
 */
@RestController
@RequestMapping("/admin/api/feedback")
public class ConsoleFeedbackController {

    /** 反馈分页 VO（带页码/降级标记，与对话审计同款结构）。 */
    public record FeedbackPageVO(
            long total, int page, int size, boolean unavailable, List<FeedbackRowVO> items) {
    }

    private final ConsoleFeedbackService feedbackService;

    public ConsoleFeedbackController(ConsoleFeedbackService feedbackService) {
        this.feedbackService = feedbackService;
    }

    @GetMapping
    public Result<FeedbackPageVO> list(
            @RequestParam(defaultValue = "") String query,
            @RequestParam(defaultValue = "") String rating,
            @RequestParam(defaultValue = "") String startDate,
            @RequestParam(defaultValue = "") String endDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        int safePage = Math.max(page, 1);
        PageResult<FeedbackRowVO> pr = feedbackService.page(query, rating, startDate, endDate, safePage, safeSize);
        return ResponseHelper.ok(new FeedbackPageVO(
                pr.total(), safePage, safeSize, pr.total() < 0, pr.records()));
    }

    @GetMapping("/stats")
    public Result<FeedbackStatsVO> stats(@RequestParam(defaultValue = "14") int days) {
        return ResponseHelper.ok(feedbackService.stats(days));
    }
}