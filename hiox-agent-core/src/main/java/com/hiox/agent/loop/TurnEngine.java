package com.hiox.agent.loop;

import com.hiox.agent.context.ContextAssembler;
import com.hiox.agent.context.SystemPromptAssembler;
import com.hiox.agent.context.SystemPrompts;
import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessPipeline;
import com.hiox.agent.session.ClarifyPending;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.skill.SkillRegistry;
import com.hiox.agent.tool.SandboxedToolExecutor;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.common.ErrorCode;
import com.hiox.common.HioxException;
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

/**
 * 回合引擎：整个 Harness 的心脏——只保留<b>回合状态机与编排</b>职责，
 * 阶段性执行逻辑下沉到协作类（各自单一职责）：
 *
 * <ul>
 *   <li>{@link ToolRoundExecutor}：一轮 tool_calls → 协议配对观察（串/并行编排、Hook、事件播报）；</li>
 *   <li>{@link SkillLoadHandler}：skill 工具拦截——正文以伪装 user 消息进上下文；</li>
 *   <li>{@link ClarifySupport}：ask_clarify 参数解析（兜底选项过滤）与应答合并；</li>
 *   <li>{@link TurnOutputFinalizer}：占位符→附件、证据→引用、实体槽位记忆；</li>
 *   <li>{@link TurnContext}/{@link Conversation}：回合可变载体与 append-only 消息序列。</li>
 * </ul>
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

    public record Policies(int maxModelRounds, Duration wallClock,
                           Duration firstTokenTimeout, int inputTokenBudget) {
        public static Policies defaults() {
            return new Policies(8, Duration.ofSeconds(180),
                    Duration.ofSeconds(8), 24_000);
        }
    }

    private final SessionRepository sessions;
    private final EventChannel events;
    private final ChatModelClient modelChain;
    private final ToolRegistry tools;
    private final PreprocessPipeline pipeline;
    private final Policies policies;
    private final ContextAssembler assembler;
    private final SystemPromptAssembler promptAssembler;
    private final SkillRegistry skills;
    private final ClarifySupport clarifySupport = new ClarifySupport();
    private final SkillLoadHandler skillLoader;
    private final ToolRoundExecutor toolExecutor;
    private final TurnOutputFinalizer outputFinalizer;

    public TurnEngine(SessionRepository sessions, EventChannel events, ChatModelClient modelChain,
                      ToolRegistry tools, SandboxedToolExecutor sandbox,
                      PreprocessPipeline pipeline, ExtensionRegistry registry, Policies policies) {
        this(sessions, events, modelChain, tools, sandbox, pipeline, registry, policies,
                SkillRegistry.empty());
    }

    public TurnEngine(SessionRepository sessions, EventChannel events, ChatModelClient modelChain,
                      ToolRegistry tools, SandboxedToolExecutor sandbox,
                      PreprocessPipeline pipeline, ExtensionRegistry registry, Policies policies,
                      SkillRegistry skills) {
        this.sessions = sessions;
        this.events = events;
        this.modelChain = modelChain;
        this.tools = tools;
        this.pipeline = pipeline;
        this.policies = policies == null ? Policies.defaults() : policies;
        this.assembler = new ContextAssembler(this.policies.inputTokenBudget());
        this.promptAssembler = new SystemPromptAssembler();
        this.skills = skills == null ? SkillRegistry.empty() : skills;
        this.skillLoader = new SkillLoadHandler(this.skills);
        this.toolExecutor = new ToolRoundExecutor(tools, sandbox, registry,
                this.skillLoader, this.clarifySupport, events);
        this.outputFinalizer = new TurnOutputFinalizer(registry, events);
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
            emit(sessionId, new AgentEvent.TurnCompleted("busy", events.currentSeq(sessionId)));
            return;
        }
        try {
            // 重新生成：先丢弃最后一轮问答（内存+持久化），旧回答不再进入本轮上下文
            if (input.regenerate() && state.dropLastTurn()) {
                sessions.save(state);
                log.info("[turn] regenerate: session {} 最后一轮已丢弃", sessionId);
            }
            runTurn(new TurnContext(state, input, modelChain.descriptor()));
        } finally {
            sessions.unlockTurn(sessionId);
        }
    }

    // ---------------------------------------------------------------- 回合骨架

    /** 回合骨架：开事件 → 准备（可短路）→ AGENT 循环 → 收尾；任何异常都翻译成降级闭环。 */
    private void runTurn(TurnContext t) {
        try {
            emit(t.sid, new AgentEvent.TurnStarted(t.turnId));
            if (!prepareTurn(t)) {
                return; // 管道失败 / 转人工 / 澄清已在准备阶段闭环
            }
            if (runAgentLoop(t)) {
                settleTurn(t);
            }
        } catch (Throwable unexpected) {
            log.error("[turn] session {} unexpected failure", t.sid, unexpected);
            degradeAndComplete(t.state, "INTERNAL_ERROR", ErrorCode.INTERNAL_ERROR.friendlyMessage());
        }
    }

    /**
     * 准备阶段：澄清回答合并 → 前置管道（规范化/审核/指代消解/路由/证据预取）→ 路由分流。
     *
     * @return false 表示回合已在非 AGENT 分支闭环，无需进入模型循环
     */
    private boolean prepareTurn(TurnContext t) {
        String effectiveQuery = clarifySupport.resolveAnswer(t.state, t.input);

        var pc = new PreprocessContext(t.state, effectiveQuery);
        if (!pipeline.process(pc)) {
            degradeAndComplete(t.state, "PIPELINE_CRITICAL_FAILED", ErrorCode.INTERNAL_ERROR.friendlyMessage());
            return false;
        }
        t.pc = pc;
        t.effectiveQuery = pc.workingText();

        if (pc.route() == com.hiox.agent.pipeline.RouterDecision.HUMAN_FASTPATH) {
            cannedHumanHandoff(t, pc.rawText());
            return false;
        }
        if (pc.isClarifyRequested()) {
            returnWithClarify(t, pc.rawText(),
                    new ClarifyPending(pc.clarifyQuestion(), pc.clarifyOptions(), true));
            return false;
        }
        ensureSkillListing(t);
        t.convo = new Conversation(buildStablePrefix(t));
        return true;
    }

    /**
     * 技能目录注入（幂等）：目录是会话级固定内容——首轮生成并写入会话状态，
     * 恒定插在 system 消息之后第一位；后续轮原样复用，字节不变。
     * 新会话才重新生成；skills 为空时置空串标记"已处理"。
     */
    private void ensureSkillListing(TurnContext t) {
        if (t.state.skillListing() != null) {
            return;
        }
        t.state.setSkillListing(skills.listing());
    }

    /**
     * 稳定前缀组装：system=纯静态两档（逐轮字节不变）→ 技能目录（会话级固定）→
     * 近期历史 → 追加式注入消息（会话状态/证据对）→ 本次用户消息。
     * 除尾部追加外无任何中间插入。本轮注入消息随轮持久化（rememberTurn），
     * 重放时停留在自己轮次的位置。
     */
    private List<ChatMessage> buildStablePrefix(TurnContext t) {
        ContextAssembler.Assembled assembled = assembler.assemble(t.state,
                promptAssembler.assemble(),
                t.state.skillListing(),
                t.pc.evidence(), t.effectiveQuery, t.input.imageUrls());
        t.injectedContents.addAll(assembled.injectedMessages());
        return assembled.toRequest();
    }

    // ---------------------------------------------------------------- AGENT 状态机

    /**
     * AGENT 状态机：MODEL_STREAMING ⇄ TOOL_EXECUTING（≤ maxModelRounds）。
     *
     * @return true 仅当循环自然结束（终答完成或步数耗尽），需要统一收尾
     */
    private boolean runAgentLoop(TurnContext t) {
        for (int round = 1; round <= policies.maxModelRounds() && !t.finishedByText; round++) {
            long remainingMs = remainingMs(t.startNanos);
            if (remainingMs <= 200) {
                degradeAndComplete(t.state, "TURN_TIMEOUT", "本轮回复超时，请稍后重试");
                return false;
            }
            RoundRun run = callModel(t, remainingMs);
            if (handleRoundFailure(t, run)) {
                return false;
            }
            t.lastUsage = run.usage != null ? run.usage : t.lastUsage;

            if (run.toolCalls.isEmpty()) {
                finishByText(t, run);
                continue;
            }
            ToolRoundExecutor.RoundOutcome outcome =
                    toolExecutor.execute(t, run.toolCalls, round, remainingMs);
            t.answer.append(run.textSafe()); // 工具轮解说词进历史/落库，但不外发
            // 协议配对：assistant 的 tool_calls 必须先于 tool 观察消息，只允许向后追加
            t.convo.append(ChatMessage.assistantWithTools(run.textSafe(), outcome.uses()));
            t.convo.appendAll(outcome.observations());

            if (outcome.clarify() != null) {
                returnWithClarify(t, t.effectiveQuery, outcome.clarify());
                return false;
            }
            if (outcome.transferHuman()) {
                cannedHumanHandoff(t, t.pc.rawText());
                return false;
            }
        }
        return true;
    }

    /** 发起一轮模型流式调用并阻塞至终态；错误/超时都收敛为 {@link RoundRun} 字段。 */
    private RoundRun callModel(TurnContext t, long remainingMs) {
        RoundRun run = new RoundRun();
        ChatRequest req = new ChatRequest(t.convo.snapshot(), tools.declarations(), 0.3d, 2048);
        ChatCallHandle callHandle = modelChain.stream(req,
                Duration.ofMillis(Math.min(policies.firstTokenTimeout().toMillis(), remainingMs)), run);
        run.await(Math.min(remainingMs, policies.wallClock().toMillis()), callHandle::close);
        if (run.usedModel != null) {
            t.usedModel = run.usedModel;
        }
        return run;
    }

    /**
     * 模型轮失败的两条挽救路径：有部分产出的体面收尾 / 无产出的静态兜底。
     *
     * @return true 表示回合已闭环
     */
    private boolean handleRoundFailure(TurnContext t, RoundRun run) {
        if (run.error == null) {
            return false;
        }
        if (!run.text.isEmpty()) {
            // 中段失败：保留部分内容并体面收尾（架构 §7.3）。
            // 纯文本轮才回放已生成部分；工具轮的解说词始终不外发。
            String partial = run.text.toString() + "\n\n（回答生成中断，以上为已完成部分。）";
            log.warn("[turn] session {} mid-stream failure: {}", t.sid, run.error.toString());
            emit(t.sid, new AgentEvent.TurnDegraded(modelErrorCode(run.error), "回答生成中断",
                    run.error.toString()));
            if (run.toolCalls.isEmpty()) {
                emit(t.sid, new AgentEvent.DeltaText(partial));
            }
            rememberTurn(t, t.pc.rawText(), partial);
            complete(t.state, "degraded");
            return true;
        }
        // 无产出失败：链已尽力，走静态应答兜底
        log.warn("[turn] session {} model round failed without output: {}",
                t.sid, run.error.toString());
        degradeAndComplete(t.state, modelErrorCode(run.error), safeTip(run.error), run.error.toString());
        return true;
    }

    /** 纯文本终答：整段生成完毕后按句分片回放（保留流式观感）。 */
    private void finishByText(TurnContext t, RoundRun run) {
        String text = run.text.toString();
        if (run.finishReason == FinishReason.LENGTH) {
            text += "\n\n[回复因长度截断]";
        }
        t.answer.append(text);
        emitPaced(t.sid, text);
        t.finishedByText = true;
    }

    // ---------------------------------------------------------------- 收尾

    /** 收尾：占位符→附件、证据→引用、用量上报、落历史、事件闭环。 */
    private void settleTurn(TurnContext t) {
        String answer = t.answer.toString();
        if (!t.finishedByText) {
            answer += "\n\n[系统] 本轮处理步数已达上限，以上为目前能确认的信息。";
        }
        outputFinalizer.finalizeOutput(t.state, answer, t.pc);
        if (t.lastUsage != null) {
            emit(t.sid, new AgentEvent.UsageReported(t.usedModel.name(),
                    t.lastUsage.promptTokens(), t.lastUsage.completionTokens()));
        }
        rememberTurn(t, t.pc.rawText(), answer);
        complete(t.state, "stop");
    }

    /** 转人工话术 + 落历史 + 闭环（路由命中与工具触发共用）。一期无人工坐席：如实引导服务热线。 */
    private void cannedHumanHandoff(TurnContext t, String userText) {
        String canned = promptAssembler.transferHumanCanned();
        emit(t.sid, new AgentEvent.DeltaText(canned));
        rememberTurn(t, userText, canned);
        complete(t.state, "human_handoff");
    }

    /** 澄清请求出口：事件 + 挂起会话 + 落历史 + 闭环。 */
    private void returnWithClarify(TurnContext t, String userPreview, ClarifyPending pending) {
        emit(t.sid, new AgentEvent.ClarifyRequested(pending.question(), pending.options()));
        t.state.setPendingClarify(pending);
        rememberTurn(t, userPreview, "[向用户澄清] " + pending.question());
        complete(t.state, "clarify");
    }

    private void rememberTurn(TurnContext t, String user, String assistant) {
        t.state.addTurn(user, assistant, events.currentSeq(t.sid), t.injectedContents);
        sessions.save(t.state);
    }

    /** 终态事件：携带本轮事件序号（= 历史表 turn_seq），前端反馈按此定位轮次。 */
    private void complete(SessionState s, String reason) {
        emit(s.id(), new AgentEvent.TurnCompleted(reason, events.currentSeq(s.id())));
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
            return "AI 服务暂时全部繁忙。您可以稍后再试。";
        }
        return "服务出现波动，本条回答未能完成。请稍后重试。";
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
