package com.hiox.server.api.console;

import com.hiox.common.response.PageResult;
import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.storage.mysql.vo.ConversationDetailVO;
import com.hiox.storage.mysql.vo.ConversationRowVO;
import com.hiox.storage.mysql.vo.EventReplayVO;
import com.hiox.server.service.console.ConsoleConversationService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 对话审计接口：会话分页 / 详情（轮次）/ 删除 / 事件回放 / Step-Span 追踪。
 */
@RestController
@RequestMapping("/admin/api/conversations")
public class ConsoleConversationController {

    /** 会话分页 VO（带页码/降级标记，比通用 PageResult 多审计场景字段）。 */
    public record ConversationPageVO(
            long total, int page, int size, boolean unavailable, List<ConversationRowVO> items) {
    }

    private final ConsoleConversationService conversationService;

    public ConsoleConversationController(ConsoleConversationService conversationService) {
        this.conversationService = conversationService;
    }

    @GetMapping
    public Result<ConversationPageVO> list(
            @RequestParam(defaultValue = "") String query,
            @RequestParam(defaultValue = "") String startDate,
            @RequestParam(defaultValue = "") String endDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        int safePage = Math.max(page, 1);
        PageResult<ConversationRowVO> pr = conversationService.page(query, startDate, endDate, safePage, safeSize);
        return ResponseHelper.ok(new ConversationPageVO(
                pr.total(), safePage, safeSize, pr.total() < 0, pr.records()));
    }

    @GetMapping("/{id}")
    public Result<ConversationDetailVO> detail(@PathVariable String id) {
        return ResponseHelper.ok(conversationService.detail(id));
    }

    /** Turn Step/Span 追踪：某会话全部 Span（前端按 turn_seq 分组还原成 Span 树）。 */
    @GetMapping("/{id}/spans")
    public Result<List<com.hiox.storage.mysql.vo.TurnSpanVO>> spans(@PathVariable String id) {
        return ResponseHelper.ok(conversationService.spans(id));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        conversationService.delete(id);
        return ResponseHelper.ok();
    }

    @GetMapping("/{id}/events")
    public Result<EventReplayVO> events(
            @PathVariable String id,
            @RequestParam(defaultValue = "0") long afterSeq,
            @RequestParam(defaultValue = "0") int limit) { // limit<=0：回放全部事件
        return ResponseHelper.ok(conversationService.replayEvents(id, afterSeq, limit));
    }
}
