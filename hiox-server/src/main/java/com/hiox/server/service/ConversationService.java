package com.hiox.server.service;

import com.hiox.server.api.dto.MessageRequest;
import jakarta.validation.Valid;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 会话门面接口：把 EventChannel 事件流桥接到 SSE。
 *
 * 契约：先订阅、后跑回合（事件绝不丢失）；TurnCompleted 到达后由引擎语义收流；
 * 入口错误转化为 `error` 事件帧而非 HTTP 5xx —— 保持流式协议统一。
 */
public interface ConversationService {

    String createConversation(String userId, String channelName);

    void handleMessage(String conversationId, @Valid MessageRequest req, SseEmitter emitter);

    /** 断线重放：只回放历史序列，不发实时（前端补齐后再走正常消息通道）。 */
    void replay(String conversationId, long afterSeq, SseEmitter emitter);
}
