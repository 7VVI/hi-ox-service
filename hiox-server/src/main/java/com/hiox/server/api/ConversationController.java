package com.hiox.server.api;

import com.hiox.common.ErrorCode;
import com.hiox.common.HioxException;
import com.hiox.server.api.dto.MessageRequest;
import com.hiox.server.service.ConversationService;
import com.hiox.server.service.FeedbackService;
import com.hiox.server.service.TitleService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/**
 * 会话接口（SSE 流式，协议见架构文档 §14）。
 * 鉴权占位：真实部署在网关层做 JWT 校验并把 userId 注入请求头。
 */
@RestController
@RequestMapping("/api/v1")
public class ConversationController {

    private final ConversationService conversations;
    private final TitleService titles;
    private final FeedbackService feedbacks;

    public ConversationController(ConversationService conversations, TitleService titles,
                                  FeedbackService feedbacks) {
        this.conversations = conversations;
        this.titles = titles;
        this.feedbacks = feedbacks;
    }

    public record CreateConversationRequest(String userId, String channel) {
    }

    /** 点赞点踩请求体：turnSeq 来自 turn.completed 帧（对齐历史表轮次序号）。 */
    public record FeedbackRequest(String rating, Long turnSeq, String turnId) {
    }

    @PostMapping("/conversations")
    public Map<String, Object> create(@RequestBody(required = false) CreateConversationRequest body) {
        String uid = body == null || body.userId() == null || body.userId().isBlank()
                ? "anonymous" : body.userId();
        return Map.of("conversationId", conversations.createConversation(uid,
                body == null ? null : body.channel()));
    }

    /** 发送消息：响应为 SSE 事件流。 */
    @PostMapping(value = "/conversations/{cid}/messages", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter message(@PathVariable String cid, @Valid @RequestBody MessageRequest req) {
        SseEmitter emitter = new SseEmitter(300_000L);
        emitter.onTimeout(emitter::complete);
        emitter.onError(t -> { /* 客户端断开由 service 内部 broken 标记处理 */ });
        conversations.handleMessage(cid, req, emitter);
        return emitter;
    }

    /** 断线重放 / 历史回看。 */
    @GetMapping(value = "/conversations/{cid}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter replay(@PathVariable String cid,
                             @RequestParam(name = "afterSeq", defaultValue = "0") long afterSeq) {
        SseEmitter emitter = new SseEmitter(120_000L);
        emitter.onTimeout(emitter::complete);
        conversations.replay(cid, afterSeq, emitter);
        return emitter;
    }

    /** 会话标题：首个 turn 后由 LLM 异步总结；未升级前为首条消息截断（兜底策略）。 */
    @GetMapping("/conversations/{cid}/title")
    public Map<String, Object> title(@PathVariable String cid) {
        String title = titles.titleOf(cid);
        return Map.of("title", title == null ? "" : title);
    }

    /**
     * 点赞点踩：一轮一评。同一轮次重复提交由唯一键幂等（先到先得），
     * 前端已本地锁定不再重复调用；本接口对聊天主链路零阻塞（best-effort）。
     */
    @PostMapping("/conversations/{cid}/feedback")
    public Map<String, Object> feedback(@PathVariable String cid,
                                        @RequestBody(required = false) FeedbackRequest req) {
        feedbacks.record(cid, req == null ? null : req.rating(),
                req == null ? null : req.turnSeq(), req == null ? null : req.turnId());
        return Map.of("accepted", true);
    }
}
