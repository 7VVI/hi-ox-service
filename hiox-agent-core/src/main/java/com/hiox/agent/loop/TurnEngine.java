package com.hiox.agent.loop;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.context.ContextAssembler;
import com.hiox.agent.context.SystemPrompts;
import com.hiox.agent.dto.Attachment;
import com.hiox.agent.dto.Citation;
import com.hiox.agent.dto.ClarifyOption;
import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.finalize.PlaceholderResolver;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessPipeline;
import com.hiox.agent.session.ClarifyPending;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.session.SlotMemory;
import com.hiox.agent.tool.SandboxedToolExecutor;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.common.ErrorCode;
import com.hiox.common.HioxException;
import com.hiox.common.Json;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.ChatMessage;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;

/**
 * 回合引擎：整个 Harness 的心脏。
 *
 * 状态机：RECEIVED → PREPROCESS → (CLARIFY | HUMAN_FASTPATH | AGENT)
 *         AGENT: MODEL_STREAMING ⇄ TOOL_EXECUTING （≤ maxModelRounds）
 *       → FINALIZING → 终态事件。
 *
 * 无崩溃原则落地：
 * - 最外层 catch-all：任何异常翻译成 TurnDegraded + TurnCompleted 双事件闭环；
 * - 模型失败分"无产出/有部分产出"两条挽救路径；工具失败回灌观察文本让模型体面应对；
 * - 会话级互斥防并发回合交错；回合看门狗保证任何回合都会终结。
 */
public final class TurnEngine {

    private static final Logger log = LoggerFactory.getLogger(TurnEngine.class);

    /** 【产品:P102】【文档:D55】 等富媒体占位符。 */
    static final java.util.regex.Pattern PLACEHOLDER =
            java.util.regex.Pattern.compile("【(产品|文档|图片|链接)\\s*[:：]\\s*([A-Za-z0-9_-]+)】");

    public record Policies(int maxModelRounds, java.time.Duration wallClock,
                           java.time.Duration firstTokenTimeout, int inputTokenBudget) {
        public static Policies defaults() {
            return new Policies(8, java.time.Duration.ofSeconds(180),
                    java.time.Duration.ofSeconds(8), 24_000);
        }
    }

    private final SessionRepository sessions;
    private final EventChannel events;
    private final ChatModelClient modelChain;
    private final ToolRegistry tools;
    private final SandboxedToolExecutor sandbox;
    private final PreprocessPipeline pipeline;
    private final ExtensionRegistry registry;
    private final Policies policies;
    private final ContextAssembler assembler;

    public TurnEngine(SessionRepository sessions, EventChannel events, ChatModelClient modelChain,
                      ToolRegistry tools, SandboxedToolExecutor sandbox,
                      PreprocessPipeline pipeline, ExtensionRegistry registry, Policies policies) {
        this.sessions = sessions;
        this.events = events;
        this.modelChain = modelChain;
        this.tools = tools;
        this.sandbox = sandbox;
        this.pipeline = pipeline;
        this.registry = registry;
        this.policies = policies == null ? Policies.defaults() : policies;
        this.assembler = new ContextAssembler(this.policies.inputTokenBudget());
    }

    /**
     * 处理一条用户输入并跑完一个完整回合（阻塞至终态事件发出）。
     * 调用方应已通过 {@link EventChannel#subscribe} 订阅输出流。
     *
     * @throws HioxException 会话不存在等入口错误（不进入事件流的场景）
     */
    public void handle(String sessionId, UserInput input) {
        SessionState state = sessions.find(sessionId)
                .orElseThrow(() -> HioxException.of(ErrorCode.CONVERSATION_NOT_FOUND, "会话 %s 不存在", sessionId));
        if (!sessions.tryLockTurn(sessionId)) {
            emit(sessionId, new AgentEvent.TurnDegraded("TURN_BUSY", ErrorCode.TURN_BUSY.friendlyMessage()));
            emit(sessionId, new AgentEvent.TurnCompleted("busy"));
            return;
        }
        try {
            runTurn(state, input);
        } finally {
            sessions.unlockTurn(sessionId);
        }
    }

    // ---------------------------------------------------------------- turn

    private void runTurn(SessionState state, UserInput input) {
        long startNanos = System.nanoTime();
        String sid = state.id();
        String turnId = com.hiox.common.Ids.id("t");
        try {
            emit(sid, new AgentEvent.TurnStarted(turnId));

            // ---- 澄清回答 → 有效查询合并
            String effectiveQuery = resolveClarifyAnswerToQuery(state, input);

            // ---- 前置管道：规范化 / 审核 / 指代消解 / 路由 / 证据预取
            var pc = new PreprocessContext(state, effectiveQuery);
            if (!pipeline.process(pc)) {
                degradeAndComplete(state, "PIPELINE_CRITICAL_FAILED", ErrorCode.INTERNAL_ERROR.friendlyMessage());
                return;
            }
            effectiveQuery = pc.workingText();

            if (pc.route() == com.hiox.agent.pipeline.RouterDecision.HUMAN_FASTPATH) {
                String canned = SystemPrompts.transferHumanCanned();
                emit(sid, new AgentEvent.DeltaText(canned));
                rememberTurn(state, pc.rawText(), canned);
                complete(state, "human_handoff");
                return;
            }
            if (pc.isClarifyRequested()) {
                returnWithClarify(state, pc.rawText(),
                        new ClarifyPending(pc.clarifyQuestion(), pc.clarifyOptions(), true));
                return;
            }

            // ---- 组装基础消息（turn 内固定前缀）
            List<String> evidenceTexts = pc.evidence().stream()
                    .map(e -> e.title() + ": " + e.snippet())
                    .toList();
            ContextAssembler.Assembled assembled =
                    assembler.assemble(state,
                            SystemPrompts.assemble(state, effectiveQuery, List.of()),
                            evidenceTexts, effectiveQuery, input.imageUrls());

            List<ChatMessage> convo = new ArrayList<>(assembled.toRequest());

            StringBuilder finalAnswer = new StringBuilder();
            ModelDescriptor usedModel = modelChain.descriptor();
            Usage lastUsage = null;
            boolean finishedByText = false;

            for (int round = 1; round <= policies.maxModelRounds() && !finishedByText; round++) {
                long remainingMs = remainingMs(startNanos);
                if (remainingMs <= 200) {
                    degradeAndComplete(state, "TURN_TIMEOUT", "本轮回复超时，请稍后重试");
                    return;
                }
                Duration firstToken = Duration.ofMillis(
                        Math.min(policies.firstTokenTimeout().toMillis(), remainingMs));

                RoundRun run = new RoundRun();
                ChatRequest req = new ChatRequest(List.copyOf(convo), tools.declarations(), 0.3d, 2048);
                ChatCallHandle callHandle = modelChain.stream(req, firstToken, run);
                run.await(Math.min(remainingMs, policies.wallClock().toMillis()), () -> callHandle.close());

                usedModel = run.usedModel != null ? run.usedModel : usedModel;

                if (run.error != null && !run.text.isEmpty()) {
                    // 中段失败：保留部分内容并体面收尾（架构 §7.3）。
                    // 纯文本轮才回放已生成部分；工具轮的解说词始终不外发。
                    String partial = run.text.toString() + "\n\n（回答生成中断，以上为已完成部分。）";
                    log.warn("[turn] session {} mid-stream failure: {}", sid, run.error.toString());
                    emit(sid, new AgentEvent.TurnDegraded(modelErrorCode(run.error), "回答生成中断",
                            run.error.toString()));
                    if (run.toolCalls.isEmpty()) {
                        emit(sid, new AgentEvent.DeltaText(partial));
                    }
                    rememberTurn(state, pc.rawText(), partial);
                    complete(state, "degraded");
                    return;
                }
                if (run.error != null) {
                    // 无产出失败：链已尽力，走静态应答兜底
                    log.warn("[turn] session {} model round failed without output: {}",
                            sid, run.error.toString());
                    degradeAndComplete(state, modelErrorCode(run.error), safeTip(run.error),
                            run.error.toString());
                    return;
                }

                lastUsage = run.usage != null ? run.usage : lastUsage;

                if (!run.toolCalls.isEmpty()) {
                    finalAnswer.append(run.textSafe());
                    String assistantText = run.textSafe();
                    List<ChatMessage.ToolUse> uses = new ArrayList<>();
                    List<ChatMessage> observations = new ArrayList<>();
                    ClarifyPending clarify = null;
                    boolean transferHuman = false;

                    for (int i = 0; i < run.toolCalls.size(); i++) {
                        ChatEvent.ToolCallReady tc = run.toolCalls.get(i);
                        // 优先回传模型流里的原始 tool_call id（DeepSeek 等对 id 校验严格）；
                        // 个别供应商不下发 id 时退回引擎自造 id 保证协议内配对
                        String callId = (tc.id() == null || tc.id().isBlank())
                                ? "c" + round + "_" + i : tc.id();
                        uses.add(new ChatMessage.ToolUse(callId, tc.name(), tc.argsJson()));

                        // —— 特殊工具：不走沙箱，直接驱动回合控制流
                        if ("ask_clarify".equals(tc.name())) {
                            clarify = parseClarifyArgs(tc.argsJson());
                            break;
                        }
                        if ("transfer_human".equals(tc.name())) {
                            transferHuman = true;
                            observations.add(ChatMessage.tool(callId, "{\"result\":\"transferring_to_human\"}"));
                            break;
                        }

                        // —— 常规工具：沙箱执行 + 生命周期事件 + 失败转观察
                        emit(sid, new AgentEvent.ToolStatus(tc.name(), "started", null, null));
                        long t0 = System.currentTimeMillis();
                        var ctx = ToolContext.of(sid, turnId, state);
                        var outcome = sandbox.execute(ctx, tc.name(),
                                tc.argsJson() == null || tc.argsJson().isBlank()
                                        ? Json.MAPPER.createObjectNode()
                                        : Json.readTree(tc.argsJson()));
                        long durMs = System.currentTimeMillis() - t0;
                        emit(sid, new AgentEvent.ToolStatus(tc.name(),
                                outcome.ok() ? "finished" : "failed", durMs,
                                outcome.ok() ? null : outcome.errorDetail()));

                        String obs = SandboxedToolExecutor.observationFor(tc.name(), outcome);
                        observations.add(ChatMessage.tool(callId, obs));

                        if (outcome.ok()) {
                            var res = outcome.result();
                            if (!res.attachments().isEmpty()) {
                                res.attachments().forEach(att -> rememberEntity(state, att));
                                emit(sid, new AgentEvent.AttachmentPushed(res.attachments()));
                            }
                            if (!res.citations().isEmpty()) {
                                emit(sid, new AgentEvent.CitationListed(res.citations()));
                            }
                        }
                    }

                    // 协议配对：assistant 的 tool_calls 必须先于 tool 观察消息
                    convo.add(ChatMessage.assistantWithTools(assistantText, uses));
                    convo.addAll(observations);

                    if (clarify != null) {
                        returnWithClarify(state, effectiveQuery, clarify);
                        return;
                    }
                    if (transferHuman) {
                        String canned = SystemPrompts.transferHumanCanned();
                        emit(sid, new AgentEvent.DeltaText(canned));
                        rememberTurn(state, pc.rawText(), canned);
                        complete(state, "human_handoff");
                        return;
                    }
                    continue; // 带观察结果进入下一轮模型调用
                }

                // 纯文本终答：整段生成完毕后按句分片回放（保留流式观感）
                String text = run.text.toString();
                if (run.finishReason == FinishReason.LENGTH) {
                    text += "\n\n[回复因长度截断]";
                }
                finalAnswer.append(text);
                emitPaced(sid, text);
                finishedByText = true;
            }

            // ---- 收尾
            String answer = finalAnswer.toString();
            if (!finishedByText) {
                answer += "\n\n[系统] 本轮处理步数已达上限，以上为目前能确认的信息。";
            }
            finalizeOutput(state, answer, pc);
            if (lastUsage != null) {
                emit(sid, new AgentEvent.UsageReported(usedModel.name(),
                        lastUsage.promptTokens(), lastUsage.completionTokens()));
            }
            rememberTurn(state, pc.rawText(), answer);
            complete(state, "stop");
        } catch (Throwable unexpected) {
            log.error("[turn] session {} unexpected failure", sid, unexpected);
            degradeAndComplete(state, "INTERNAL_ERROR", ErrorCode.INTERNAL_ERROR.friendlyMessage());
        }
    }

    // ------------------------------------------------------- pieces

    private String resolveClarifyAnswerToQuery(SessionState state, UserInput input) {
        if (input.kind() != UserInput.Kind.CLARIFY_ANSWER || state.pendingClarify() == null) {
            return input.text();
        }
        var pending = state.pendingClarify();
        state.setPendingClarify(null);
        if (input.clarifyOptionId() != null) {
            var chosen = pending.options().stream()
                    .filter(o -> o.id().equals(input.clarifyOptionId()))
                    .findFirst();
            if (chosen.isPresent()) {
                String label = chosen.get().label();
                String hint = chosen.get().hint();
                state.slots().put(SlotMemory.PENDING_TOPIC, label);
                return label + (hint == null || hint.isBlank() ? "" : " (" + hint + ")");
            }
        }
        return input.text() == null ? "" : input.text();
    }

    private void rememberTurn(SessionState s, String user, String assistant) {
        s.addTurn(user, assistant, events.currentSeq(s.id()));
        sessions.save(s);
    }

    /** ask_clarify 工具参数 → 挂起的澄清请求。 */
    private ClarifyPending parseClarifyArgs(String argsJson) {
        List<ClarifyOption> options = new ArrayList<>();
        String question = "能否具体说明一下您的问题？";
        try {
            var root = Json.MAPPER.readTree(argsJson == null || argsJson.isBlank() ? "{}" : argsJson);
            question = root.path("question").asText(question);
            int i = 1;
            for (var o : root.path("options")) {
                options.add(new ClarifyOption(
                        o.path("id").asText(String.valueOf(i)),
                        o.path("label").asText(""),
                        o.hasNonNull("hint") ? o.get("hint").asText() : null));
                i++;
            }
        } catch (Exception e) {
            log.warn("[turn] ask_clarify 参数解析失败，使用默认话术: {}", e.toString());
        }
        return new ClarifyPending(question, options, true);
    }

    private void returnWithClarify(SessionState state, String userPreview, ClarifyPending pending) {
        emit(state.id(), new AgentEvent.ClarifyRequested(pending.question(), pending.options()));
        state.setPendingClarify(pending);
        rememberTurn(state, userPreview, "[向用户澄清] " + pending.question());
        complete(state, "clarify");
    }

    /**
     * 占位符 → 白名单附件；证据 → 引用清单。（架构 §12 防幻觉核心）
     */
    private void finalizeOutput(SessionState state, String answer, PreprocessContext pc) {
        String sid = state.id();
        List<Attachment> resolved = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(answer);
        while (m.find()) {
            String prefix = m.group(1);
            String id = m.group(2);
            for (PlaceholderResolver r : registry.all(PlaceholderResolver.class)) {
                if (!r.prefix().equals(prefix)) {
                    continue;
                }
                r.resolve(id).ifPresent(att -> {
                    resolved.add(att);
                    rememberEntity(state, att);
                });
            }
        }
        if (!resolved.isEmpty()) {
            emit(sid, new AgentEvent.AttachmentPushed(List.copyOf(resolved)));
        }
        if (!pc.evidence().isEmpty()) {
            List<Citation> refs = new ArrayList<>();
            for (int i = 0; i < pc.evidence().size(); i++) {
                var e = pc.evidence().get(i);
                refs.add(new Citation(i + 1, e.docId(), e.title(), e.pageNo(),
                        ellipsis(e.snippet(), 160)));
            }
            emit(sid, new AgentEvent.CitationListed(refs));
        }
    }

    private void rememberEntity(SessionState state, Attachment att) {
        if (att.assetRef().startsWith("product:")) {
            state.slots().put(SlotMemory.LAST_PRODUCT_SKU, att.assetRef().substring("product:".length()));
            state.slots().put(SlotMemory.LAST_PRODUCT_NAME, att.title());
        } else if (att.assetRef().startsWith("doc:")) {
            state.slots().put(SlotMemory.LAST_DOC_ID, att.assetRef().substring("doc:".length()));
        }
    }

    private void complete(SessionState s, String reason) {
        emit(s.id(), new AgentEvent.TurnCompleted(reason));
    }

    private void degradeAndComplete(SessionState s, String code, String tip) {
        degradeAndComplete(s, code, tip, null);
    }

    private void degradeAndComplete(SessionState s, String code, String tip, String detail) {
        emit(s.id(), new AgentEvent.TurnDegraded(code, tip, detail));
        emit(s.id(), new AgentEvent.DeltaText(tip));
        complete(s, "degraded");
    }

    private void emit(String sessionId, AgentEvent event) {
        events.dispatch(sessionId, event);
    }

    /**
     * 终答分句回放：整段生成完毕后按句切分小步推送，保留打字机观感。
     * 片段数有上限（合并超长列表），总节奏 ≤ ~1s，不显著拖慢回合闭环。
     */
    private void emitPaced(String sessionId, String text) {
        List<String> pieces = splitForPacing(text);
        for (int i = 0; i < pieces.size(); i++) {
            emit(sessionId, new AgentEvent.DeltaText(pieces.get(i)));
            if (i < pieces.size() - 1) {
                try {
                    Thread.sleep(25);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break; // 被打断：已发出的保留，剩余部分放弃（回合即将终止）
                }
            }
        }
    }

    /** 按中英文句读切分；片段数超上限时等比合并。 */
    private static List<String> splitForPacing(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        List<String> pieces = new ArrayList<>();
        for (String p : text.split("(?<=。)|(?<=！)|(?<=？)|(?<=；)|(?<=\n)")) {
            if (!p.isEmpty()) {
                pieces.add(p);
            }
        }
        int maxPieces = 40;
        if (pieces.size() > maxPieces) {
            List<String> merged = new ArrayList<>();
            int perGroup = (int) Math.ceil(pieces.size() / (double) maxPieces);
            for (int i = 0; i < pieces.size(); i += perGroup) {
                merged.add(String.join("", pieces.subList(i, Math.min(i + perGroup, pieces.size()))));
            }
            return merged;
        }
        return pieces;
    }

    private long remainingMs(long startNanos) {
        return policies.wallClock().toMillis()
                - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    private static String modelErrorCode(Throwable t) {
        if (t instanceof com.hiox.model.failover.NoProviderAvailableException) {
            return ErrorCode.MODEL_ALL_CIRCUITS_OPEN.code();
        }
        return ErrorCode.MODEL_MID_STREAM_INTERRUPT.code();
    }

    private static String safeTip(Throwable t) {
        if (t instanceof com.hiox.model.failover.NoProviderAvailableException) {
            return "AI 服务暂时全部繁忙。您可以稍后再试，或点击\"转人工\"获取帮助。";
        }
        return "服务出现波动，本条回答未能完成。请稍后重试或转人工。";
    }

    private static String ellipsis(String s, int max) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    // ------------------------------------------------------------------
    // 一轮模型调用：只聚合不外发。工具轮的解说词永不进入客户端；
    // 最终纯文本轮由引擎在轮结束后按句分片回放（emitPaced）。

    private final class RoundRun implements ChatStreamHandler {

        final StringBuffer text = new StringBuffer();
        final List<ChatEvent.ToolCallReady> toolCalls = Collections.synchronizedList(new ArrayList<>());
        volatile Usage usage;
        volatile FinishReason finishReason;
        volatile ModelDescriptor usedModel;
        volatile Throwable error;
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        @Override
        public void onEvent(ChatEvent event) {
            if (event instanceof ChatEvent.ContentDelta d) {
                synchronized (text) {
                    text.append(d.text());
                }
            } else if (event instanceof ChatEvent.ToolCallReady tc) {
                toolCalls.add(tc);
            } else if (event instanceof ChatEvent.Finish f) {
                this.finishReason = f.reason();
                this.usage = f.usage();
            }
            // ReasoningDelta v1 不外发
        }

        @Override
        public void onComplete(ModelDescriptor usedModel, Usage usage) {
            if (this.usedModel == null) {
                this.usedModel = usedModel;
            }
            if (usage != null) {
                this.usage = usage;
            }
            done.complete(null);
        }

        @Override
        public void onError(Throwable t) {
            this.error = t;
            done.complete(null);
        }

        /** 阻塞至本轮终态；超时会关闭底层调用并把错误置为超时归类。 */
        void await(long wallMs, Runnable cancelAction) {
            try {
                done.get(wallMs, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                if (error == null) {
                    error = com.hiox.model.provider.ProviderFailure.of(
                            com.hiox.model.provider.ProviderFailure.Kind.CONNECT,
                            "engine-watchdog", "round deadline exceeded");
                }
                cancelAction.run();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (error == null) {
                    error = new RuntimeException("engine interrupted", ie);
                }
                cancelAction.run();
            } catch (java.util.concurrent.ExecutionException ee) {
                if (error == null) {
                    error = ee.getCause() == null ? ee : ee.getCause();
                }
            }
        }

        String textSafe() {
            synchronized (text) {
                return text.toString();
            }
        }
    }
}
