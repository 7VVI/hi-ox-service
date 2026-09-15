package com.hiox.server.service.impl;

import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.event.SequencedEvent;
import com.hiox.agent.loop.TurnEngine;
import com.hiox.agent.loop.UserInput;
import com.hiox.agent.rollout.RolloutStore;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.common.ErrorCode;
import com.hiox.common.HioxException;
import com.hiox.common.Json;
import com.hiox.media.asr.AsrDispatcher;
import com.hiox.server.api.dto.MessageRequest;
import com.hiox.server.service.AssetStore;
import com.hiox.server.service.ConversationService;
import com.hiox.server.service.TitleService;
import com.hiox.server.service.stats.ActiveSessionStatsService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 会话门面实现：把 EventChannel 事件流桥接到 SSE。
 */
@Service
public class ConversationServiceImpl implements ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationServiceImpl.class);

    private final SessionRepository sessions;
    private final TurnEngine engine;
    private final EventChannel channel;
    private final RolloutStore rollouts;
    private final AsrDispatcher asr;
    private final AssetStore assets;
    private final TitleService titles;
    private final ActiveSessionStatsService activeStats;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public ConversationServiceImpl(SessionRepository sessions, TurnEngine engine,
                                   EventChannel channel, RolloutStore rollouts,
                                   AsrDispatcher asr, AssetStore assets, TitleService titles,
                                   ActiveSessionStatsService activeStats) {
        this.sessions = sessions;
        this.engine = engine;
        this.channel = channel;
        this.rollouts = rollouts;
        this.asr = asr;
        this.assets = assets;
        this.titles = titles;
        this.activeStats = activeStats;
    }

    @Override
    public String createConversation(String userId, String channelName) {
        var s = sessions.create(userId, channelName == null ? "web" : channelName);
        sessions.save(s);
        return s.id();
    }

    @Override
    public void handleMessage(String conversationId, @Valid MessageRequest req, SseEmitter emitter) {
        sessions.find(conversationId)
                .or(() -> recoverSession(conversationId))
                .orElseThrow(() -> HioxException.of(ErrorCode.CONVERSATION_NOT_FOUND,
                        "%s", conversationId));

        // 重启后首次触达该会话：事件序号从持久化最大 seq 续起，避免新事件主键冲突被丢弃
        channel.ensureSeq(conversationId, () -> rollouts.tailSeq(conversationId));

        activeStats.record(conversationId); // 异步 SADD，不阻塞聊天链路

        executor.submit(() -> {
            AtomicBoolean broken = new AtomicBoolean(false);
            EventChannel.Subscription sub = channel.subscribe(conversationId,
                    ev -> forward(emitter, ev, broken));
            try {
                engine.handle(conversationId, toUserInput(conversationId, req));
                titles.onFirstTurnCompleted(conversationId); // 首个 turn 后异步生成标题（LLM 优先，熔断滑落截断策略）
            } catch (HioxException he) {
                sendErrorFrame(emitter, broken, he.errorCode().code(), he.getMessage());
            } catch (Exception unexpected) {
                log.error("[sse] session {} handle failed", conversationId, unexpected);
                sendErrorFrame(emitter, broken, ErrorCode.INTERNAL_ERROR.code(),
                        "服务内部错误，请稍后重试");
            } finally {
                sub.close();
                completeQuietly(emitter);
            }
        });
    }

    /**
     * 恢复因服务重启而脱离内存的会话：rollout 事件日志里有记录即视为真实会话，
     * 重建 SessionState 并登记（slot/历史等上下文从会话快照恢复，见 FileSessionRepository）；
     * 完全没有记录的 ID 仍按"会话不存在"处理，避免任意串号凭空建会话。
     */
    private Optional<SessionState> recoverSession(String conversationId) {
        if (rollouts.tailSeq(conversationId) <= 0) {
            return Optional.empty();
        }
        log.info("[sse] 会话 {} 不在内存，按 rollout 记录恢复会话骨架", conversationId);
        var s = new SessionState(conversationId, "anonymous", "web");
        sessions.save(s);
        return Optional.of(s);
    }

    @Override
    public void replay(String conversationId, long afterSeq, SseEmitter emitter) {
        executor.submit(() -> {
            List<SequencedEvent> backlog = rollouts.replayAfter(conversationId, afterSeq);
            if (backlog.isEmpty() && !sessions.find(conversationId).isPresent()) {
                sendErrorFrame(emitter, new AtomicBoolean(false),
                        ErrorCode.CONVERSATION_NOT_FOUND.code(), "会话不存在");
                completeQuietly(emitter);
                return;
            }
            for (SequencedEvent ev : backlog) {
                forward(emitter, ev, new AtomicBoolean(false));
            }
            completeQuietly(emitter);
        });
    }

    // ------------------------------------------------------------- internals

    private void forward(SseEmitter emitter, SequencedEvent ev, AtomicBoolean broken) {
        if (broken.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .id(Long.toString(ev.seq()))
                    .name(protocolTypeOf(ev))
                    .data(Json.toJson(ev.payload())));
        } catch (IOException | IllegalStateException e) {
            broken.set(true); // 客户端断开：静默停发，引擎继续跑完并落 rollout
        }
    }

    /** 映射到对外的 SSE event 名（与架构文档 §14.2 一致）。 */
    private static String protocolTypeOf(SequencedEvent ev) {
        return switch (ev.payload()) {
            case AgentEvent.TurnStarted ignored -> "turn.started";
            case AgentEvent.DeltaText ignored -> "delta.text";
            case AgentEvent.ReasoningDelta ignored -> "reasoning.delta";
            case AgentEvent.LoopText ignored -> "loop.text";
            case AgentEvent.ToolStatus ignored -> "tool.status";
            case AgentEvent.AttachmentPushed ignored -> "attachment.pushed";
            case AgentEvent.CitationListed ignored -> "citation.listed";
            case AgentEvent.ClarifyRequested ignored -> "clarify.requested";
            case AgentEvent.ClarifyAnswered ignored -> "clarify.answered";
            case AgentEvent.UsageReported ignored -> "usage.reported";
            case AgentEvent.TurnDegraded ignored -> "turn.degraded";
            case AgentEvent.TurnCompleted ignored -> "turn.completed";
        };
    }

    private void sendErrorFrame(SseEmitter emitter, AtomicBoolean broken, String code, String msg) {
        if (broken.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name("error")
                    .data(Json.toJson(java.util.Map.of("code", code, "message", msg))));
        } catch (Exception ignoreOnBrokenStream) {
            // 流已断，静默
        }
    }

    private UserInput toUserInput(String cid, MessageRequest req) {
        MessageRequest.Kind kind = req.kind() == null ? MessageRequest.Kind.TEXT : req.kind();
        return switch (kind) {
            case CLARIFY_ANSWER -> UserInput.clarifyAnswer(req.clarifyOptionId(),
                    req.text(), req.clientMsgId());
            case AUDIO -> {
                if (req.audioAssetId() == null || req.audioAssetId().isBlank()) {
                    throw HioxException.of(ErrorCode.INVALID_ARGUMENT, "audioAssetId 必填");
                }
                byte[] audio = assets.readBytes(req.audioAssetId());
                var res = asr.transcribe(audio,
                        com.hiox.media.asr.AsrProvider.AudioMeta.wav(0),
                        Duration.ofSeconds(10));
                yield UserInput.text(res.text(), req.clientMsgId());
            }
            case IMAGE -> {
                List<String> urls = req.imageAssetIds() == null ? List.of()
                        : req.imageAssetIds().stream().map(id -> "/api/v1/assets/" + id).toList();
                yield new UserInput(UserInput.Kind.IMAGE,
                        req.text() == null || req.text().isBlank() ? "(图片咨询)" : req.text(),
                        urls, null, req.clientMsgId(), false);
            }
            case TEXT -> req.regenerate()
                    ? UserInput.regenerated(req.text(), req.clientMsgId())
                    : UserInput.text(req.text(), req.clientMsgId());
        };
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignore) {
        }
    }
}
