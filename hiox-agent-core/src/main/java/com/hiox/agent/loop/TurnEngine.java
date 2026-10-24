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
import com.hiox.agent.trace.SpanSink;
import com.hiox.common.ErrorCode;
import com.hiox.common.HioxException;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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
    private final com.hiox.agent.context.ContextManager contextManager;
    private final SystemPromptAssembler promptAssembler;
    private final SkillRegistry skills;
    private final ClarifySupport clarifySupport = new ClarifySupport();
    private final SkillLoadHandler skillLoader;
    private final ToolRoundExecutor toolExecutor;
    private final TurnOutputFinalizer outputFinalizer;
    /** Span 落库出口（可观测性）：Turn 收尾时整树写入；演示/测试模式 NOOP。 */
    private final SpanSink spanSink;

    public TurnEngine(SessionRepository sessions, EventChannel events, ChatModelClient modelChain,
                      ToolRegistry tools, SandboxedToolExecutor sandbox,
                      PreprocessPipeline pipeline, ExtensionRegistry registry, Policies policies) {
        this(sessions, events, modelChain, tools, sandbox, pipeline, registry, policies,
                SkillRegistry.empty(), SpanSink.NOOP);
    }

    public TurnEngine(SessionRepository sessions, EventChannel events, ChatModelClient modelChain,
                      ToolRegistry tools, SandboxedToolExecutor sandbox,
                      PreprocessPipeline pipeline, ExtensionRegistry registry, Policies policies,
                      SkillRegistry skills) {
        this(sessions, events, modelChain, tools, sandbox, pipeline, registry, policies,
                skills, SpanSink.NOOP);
    }

    public TurnEngine(SessionRepository sessions, EventChannel events, ChatModelClient modelChain,
                      ToolRegistry tools, SandboxedToolExecutor sandbox,
                      PreprocessPipeline pipeline, ExtensionRegistry registry, Policies policies,
                      SkillRegistry skills, SpanSink spanSink) {
        this(sessions, events, modelChain, tools, sandbox, pipeline, registry, policies, skills, spanSink,
                com.hiox.agent.context.ContextManager.defaults(
                        (policies == null ? Policies.defaults() : policies).inputTokenBudget()));
    }

    public TurnEngine(SessionRepository sessions, EventChannel events, ChatModelClient modelChain,
                      ToolRegistry tools, SandboxedToolExecutor sandbox,
                      PreprocessPipeline pipeline, ExtensionRegistry registry, Policies policies,
                      SkillRegistry skills, SpanSink spanSink,
                      com.hiox.agent.context.ContextManager contextManager) {
        this.contextManager = contextManager;
        if (tools.find("read_tool_result").isEmpty()) {
            tools.register(new com.hiox.agent.tool.ReadToolResultTool(contextManager.results()));
        }
        if (tools.find("recall_raw").isEmpty()) {
            tools.register(new com.hiox.agent.tool.RecallRawTool(contextManager.memory().archive()));
        }
        this.sessions = sessions;
        this.events = events;
        this.modelChain = modelChain;
        this.tools = tools;
        this.pipeline = pipeline;
        this.policies = policies == null ? Policies.defaults() : policies;
        this.assembler = new ContextAssembler();
        this.promptAssembler = new SystemPromptAssembler();
        this.skills = skills == null ? SkillRegistry.empty() : skills;
        this.skillLoader = new SkillLoadHandler(this.skills);
        this.toolExecutor = new ToolRoundExecutor(tools, sandbox, registry,
                this.skillLoader, this.clarifySupport, events, contextManager);
        this.outputFinalizer = new TurnOutputFinalizer(registry, events);
        this.spanSink = spanSink == null ? SpanSink.NOOP : spanSink;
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
            // 跨实例取得锁后重读，避免用锁前快照覆盖刚完成的记忆。
            state = sessions.find(sessionId).orElseThrow(() ->
                    HioxException.of(ErrorCode.CONVERSATION_NOT_FOUND, "会话 %s 不存在", sessionId));
            TurnContext turn = new TurnContext(state, input, modelChain.descriptor());
            contextManager.memory().restore(state, remainingMs(turn.startNanos));
            long archiveTail = state.history().stream().mapToLong(com.hiox.agent.session.TurnSnapshot::turnSeq).max().orElse(0);
            events.ensureSeq(sessionId, () -> archiveTail);
            // 重新生成只使旧轮退出活跃分支，原文仍在归档中。
            if (input.regenerate() && !state.history().isEmpty()) {
                contextManager.memory().supersedeLast(state);
                sessions.save(state);
                log.info("[turn] regenerate: session {} 最后一轮已丢弃", sessionId);
            }
            runTurn(turn);
        } catch (RuntimeException memoryFailure) {
            log.warn("[context] 会话恢复失败，暂停本轮避免丢失历史: {}", memoryFailure.getClass().getSimpleName());
            degradeAndComplete(state, "MEMORY_UNAVAILABLE", "会话记忆暂时不可用，请稍后重试；已有记录不会被覆盖。");
        } finally {
            sessions.unlockTurn(sessionId);
        }
    }

    // ---------------------------------------------------------------- 回合骨架

    /** 回合骨架：开事件 → 准备（可短路）→ AGENT 循环 → 收尾；任何异常都翻译成降级闭环。 */
    private void runTurn(TurnContext t) {
        // Turn 根 span：边界由用户驱动——一次用户消息 → 一次最终回复（含追问/取消/降级）
        t.tracer.startRoot("turn", Map.of("turnId", t.turnId, "userPreview", preview(t.pc == null
                ? t.input.text() : t.pc.rawText())));
        try {
            emit(t.sid, new AgentEvent.TurnStarted(t.turnId));
            if (!prepareTurn(t)) {
                finishTrace(t, "COMPLETED"); // 管道失败 / 转人工 / 澄清已在准备阶段闭环
                return;
            }
            if (runAgentLoop(t)) {
                settleTurn(t);
                finishTrace(t, "COMPLETED");
            } else {
                finishTrace(t, "COMPLETED");
            }
        } catch (Throwable unexpected) {
            log.error("[turn] session {} unexpected failure", t.sid, unexpected);
            degradeAndComplete(t.state, "INTERNAL_ERROR", ErrorCode.INTERNAL_ERROR.friendlyMessage());
            t.tracer.closeAllRunning("ERROR");
            finishTrace(t, "ERROR");
        }
    }

    /** Span 树收尾：兜底关闭残留 RUNNING，整树落库（失败不影响回合）。 */
    private void finishTrace(TurnContext t, String rootStatus) {
        try {
            t.tracer.closeAllRunning(rootStatus);
            t.tracer.end(t.tracer.rootId(), rootStatus, Map.of(
                    "turnId", t.turnId,
                    "durationMs", (System.nanoTime() - t.startNanos) / 1_000_000L));
            // 轮次序号与历史表对齐；未落历史的闭环（管道失败）用当前事件序号兜底
            long turnSeq = t.spanTurnSeq >= 0 ? t.spanTurnSeq : events.currentSeq(t.sid);
            spanSink.write(t.sid, turnSeq, t.tracer.snapshot());
        } catch (Exception e) {
            log.warn("[trace] session {} span 落库失败: {}", t.sid, e.toString());
        }
    }

    private static String preview(String text) {
        if (text == null) {
            return "";
        }
        String one = text.replaceAll("\\s+", " ").trim();
        return one.length() <= 80 ? one : one.substring(0, 80) + "…";
    }

    /**
     * 准备阶段：澄清回答合并 → 前置管道（规范化/审核/指代消解/路由/证据预取）→ 路由分流。
     *
     * @return false 表示回合已在非 AGENT 分支闭环，无需进入模型循环
     */
    private boolean prepareTurn(TurnContext t) {
        ClarifySupport.Answer answer = clarifySupport.resolve(t.state, t.input);
        String effectiveQuery = answer.query();
        // 澄清应答入事件流：回放可还原"问了什么 → 用户选了什么/补充了什么"
        if (answer.details() != null) {
            emit(t.sid, answer.details());
        }

        var pc = new PreprocessContext(t.state, effectiveQuery);
        var preprocess = t.tracer.start(null, "preprocess", "STEP",
                Map.of("pipeline", "normalize/sensitive/coref/route/prefetch"));
        boolean ok;
        try {
            ok = pipeline.process(pc);
        } catch (RuntimeException e) {
            preprocess.end(t.tracer, "ERROR", Map.of("error", String.valueOf(e.getMessage())));
            throw e;
        }
        preprocess.end(t.tracer, ok ? "OK" : "FAILED", null);
        if (!ok) {
            degradeAndComplete(t.state, "PIPELINE_CRITICAL_FAILED", ErrorCode.INTERNAL_ERROR.friendlyMessage());
            return false;
        }
        t.pc = pc;
        t.effectiveQuery = pc.workingText();

        if (pc.route() == com.hiox.agent.pipeline.RouterDecision.HUMAN_FASTPATH) {
            var span = t.tracer.start(null, "route.human_fastpath", "STEP", null);
            cannedHumanHandoff(t, pc.rawText());
            span.end(t.tracer, "OK", null);
            return false;
        }
        if (pc.isClarifyRequested()) {
            var span = t.tracer.start(null, "ask_clarify", "STEP",
                    Map.of("question", preview(pc.clarifyQuestion())));
            returnWithClarify(t, pc.rawText(),
                    new ClarifyPending(pc.clarifyQuestion(), pc.clarifyOptions(), true));
            span.end(t.tracer, "OK", null);
            return false;
        }
        ensureSkillListing(t);
        var assemble = t.tracer.start(null, "assembly.stable_prefix", "STEP",
                Map.of("budgetTokens", policies.inputTokenBudget()));
        t.convo = new Conversation(buildStablePrefix(t));
        assemble.end(t.tracer, "OK", Map.of("messages", t.convo.snapshot().size()));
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
    private List<AgentMessage> buildStablePrefix(TurnContext t) {
        ContextAssembler.Assembled assembled = assembler.assemble(t.state,
                promptAssembler.assemble(),
                t.state.skillListing(),
                t.pc.evidence(), t.effectiveQuery, t.input.imageUrls());
        t.injectedContents.addAll(assembled.injectedMessages());
        t.contextWindow = contextManager.open(assembled);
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
            t.answer.append(run.textSafe()); // 工具轮解说词进历史/落库
            // 解说词同时外发为 loop.text 事件：前端时间线按发生顺序渲染（与思考/工具行交织）
            if (!run.textSafe().isBlank()) {
                emit(t.sid, new AgentEvent.LoopText(run.textSafe()));
            }
            // 协议配对：assistant 的 tool_calls 必须先于 tool 观察消息，只允许向后追加
            t.convo.append(AgentMessage.assistantWithTools(run.textSafe(), outcome.uses()));
            t.convo.appendAll(outcome.observations());
            t.rawExchanges.add(AgentMessage.assistantWithTools(run.textSafe(), outcome.uses()));
            for (var use : outcome.uses()) {
                String observation = outcome.observations().stream().filter(m -> use.id().equals(m.toolCallId()))
                        .map(AgentMessage::safeText).findFirst().orElse("控制流工具已挂起，等待用户应答");
                t.rawExchanges.add(AgentMessage.tool(use.id(), t.rawToolResults.getOrDefault(use.id(), observation)));
            }
            t.rawToolResults.clear();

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
        while (true) {
            com.hiox.agent.context.ContextManager.Prepared prepared;
            try {
                prepared = contextManager.prepare(t.sid, t.contextWindow, t.convo.snapshot(),
                        tools.declarations(), modelChain.contextWindow(), t.contextRecovery, remainingMs);
            } catch (com.hiox.agent.context.ContextLimitException limit) {
                RoundRun failed = new RoundRun();
                failed.error = limit;
                return failed;
            }
            remainingMs = remainingMs(t.startNanos);
            if (remainingMs <= 200 || Thread.currentThread().isInterrupted()) {
                RoundRun failed = new RoundRun();
                failed.error = new IllegalStateException("turn deadline exceeded");
                return failed;
            }
            RoundRun run = streamModel(t, remainingMs, prepared);
            if (run.usage != null) contextManager.observeUsage(t.contextWindow, run.usage.promptTokens());
            if (!(run.error instanceof com.hiox.model.provider.ProviderFailure failure)
                    || failure.kind() != com.hiox.model.provider.ProviderFailure.Kind.CONTEXT_OVERFLOW
                    || run.producedEvent || t.contextRecovery >= contextManager.policy().maxRecoveryAttempts()) {
                return run;
            }
            t.contextRecovery++;
            remainingMs = remainingMs(t.startNanos);
            log.info("[context] session {} 上下文超限，收紧预算后重试 {}/{}", t.sid,
                    t.contextRecovery, contextManager.policy().maxRecoveryAttempts());
        }
    }

    private RoundRun streamModel(TurnContext t, long remainingMs,
                                 com.hiox.agent.context.ContextManager.Prepared prepared) {
        RoundRun run = new RoundRun();
        // 思考增量 → reasoning.delta 事件（回放与前端「思考」步骤行共用）。
        // 模型按 token/字符推送，这里按块聚合（句末标点或 80 字符触发），避免事件量爆炸
        var reasoningBuf = new StringBuilder();
        run.reasoningSink = chunk -> {
            reasoningBuf.append(chunk);
            String buffered = reasoningBuf.toString();
            boolean sentenceEnd = buffered.endsWith("。") || buffered.endsWith(".")
                    || buffered.endsWith("！") || buffered.endsWith("!")
                    || buffered.endsWith("？") || buffered.endsWith("?") || buffered.endsWith("\n");
            if (buffered.length() >= 80 || sentenceEnd) {
                emit(t.sid, new AgentEvent.ReasoningDelta(buffered));
                reasoningBuf.setLength(0);
            }
        };
        ChatRequest req = prepared.request();
        var span = t.tracer.start(null, "llm.call", "LLM", Map.of(
                "model", modelChain.descriptor().name(),
                "messages", req.messages().size(),
                "tools", req.tools().size(),
                "contextTokens", prepared.estimatedTokens(),
                "contextBudget", prepared.budgetTokens(),
                "contextStages", prepared.stages(),
                "contextRecovery", t.contextRecovery));
        t.currentStepSpanId = span.spanId();
        try {
            ChatCallHandle callHandle = modelChain.stream(req,
                    Duration.ofMillis(Math.min(policies.firstTokenTimeout().toMillis(), remainingMs)), run);
            run.await(Math.min(remainingMs, policies.wallClock().toMillis()), callHandle::close);
        } catch (RuntimeException failure) {
            run.onError(failure);
        } finally {
            // 冲刷思考缓冲尾部（不足触发阈值的残句）
            if (!reasoningBuf.isEmpty()) {
                emit(t.sid, new AgentEvent.ReasoningDelta(reasoningBuf.toString()));
                reasoningBuf.setLength(0);
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            // Finish 事件在客户端层收敛为 onComplete（不下发引擎），轮次终态由引擎侧事实推导
            meta.put("finishReason", run.error != null ? "ERROR"
                    : !run.toolCalls.isEmpty() ? "TOOL_CALLS"
                    : run.finishReason != null ? run.finishReason.name() : "STOP");
            meta.put("textChars", run.text.length());
            meta.put("toolCalls", run.toolCalls.size());
            if (run.usage != null) {
                meta.put("promptTokens", run.usage.promptTokens());
                meta.put("completionTokens", run.usage.completionTokens());
            }
            if (run.usedModel != null) {
                meta.put("model", run.usedModel.name());
            }
            if (run.error != null) {
                meta.put("error", String.valueOf(run.error.getMessage()));
            }
            span.end(t.tracer, run.error == null ? "OK" : "ERROR", meta);
        }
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
        if (!t.rawExchanges.isEmpty()) rememberTurn(t, t.pc.rawText(), safeTip(run.error));
        degradeAndComplete(t.state, modelErrorCode(run.error), safeTip(run.error), run.error.toString());
        return true;
    }

    /** 纯文本终答：整段生成完毕后按句分片回放（保留流式观感）。 */
    private void finishByText(TurnContext t, RoundRun run) {
        String text = run.text.toString();
        if (run.finishReason == FinishReason.LENGTH) {
            text += "\n\n[回复因长度截断]";
        }
        // 输出侧提示词泄露硬闸：终答命中系统提示词指纹（章节标记/人格声明等）时整段替换。
        // 纵深防御——不依赖模型遵守防泄露指令，泄露内容绝不触达用户。
        if (PromptLeakGuard.leaking(text)) {
            log.warn("[turn] session {} blocked prompt-leak answer ({} chars), replaced",
                    t.sid, text.length());
            text = "抱歉，这部分内容涉及客服系统内部配置，不方便提供。"
                    + "您可以告诉我具体想解决的问题（如产品咨询、故障排查、售后政策），我直接为您服务。";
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
        // 文本输出事件先行：与其它轮一致，回放/前端都能看到本轮助手的文本产出
        emit(t.sid, new AgentEvent.DeltaText(pending.question()));
        emit(t.sid, new AgentEvent.ClarifyRequested(pending.question(), pending.options()));
        t.state.setPendingClarify(pending);
        rememberTurn(t, userPreview, "[向用户澄清] " + pending.question());
        complete(t.state, "clarify");
    }

    private void rememberTurn(TurnContext t, String user, String assistant) {
        long turnSeq = events.currentSeq(t.sid);
        t.spanTurnSeq = turnSeq; // Span 落库按此与历史表对齐
        var original = new ArrayList<>(t.injectedContents);
        original.removeIf(m -> m.safeText().startsWith("\n<session_context "));
        original.add(t.input.imageUrls().isEmpty() ? AgentMessage.user(user) : AgentMessage.userWithImage(user, t.input.imageUrls()));
        original.addAll(t.rawExchanges);
        original.add(AgentMessage.assistant(assistant));
        contextManager.memory().record(t.state, new com.hiox.agent.context.archive.ContextArchive.Turn(
                turnSeq, user, assistant, original), remainingMs(t.startNanos));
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
        if (isContextLimit(t)) return "CONTEXT_LIMIT";
        if (t instanceof com.hiox.model.failover.NoProviderAvailableException) {
            return ErrorCode.MODEL_ALL_CIRCUITS_OPEN.code();
        }
        return ErrorCode.MODEL_MID_STREAM_INTERRUPT.code();
    }

    private static boolean isContextLimit(Throwable t) {
        return t instanceof com.hiox.agent.context.ContextLimitException
                || t instanceof com.hiox.model.provider.ProviderFailure failure
                && failure.kind() == com.hiox.model.provider.ProviderFailure.Kind.CONTEXT_OVERFLOW;
    }

    private static String safeTip(Throwable t) {
        if (isContextLimit(t)) return "当前内容超过模型处理范围，请缩短本次输入或新建会话后重试。";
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
        /** 思考增量出口（由 callModel 注入：转发为 reasoning.delta 事件）；null=忽略 */
        volatile java.util.function.Consumer<String> reasoningSink;
        final List<ChatEvent.ToolCallReady> toolCalls = Collections.synchronizedList(new ArrayList<>());
        volatile Usage usage;
        volatile FinishReason finishReason;
        volatile ModelDescriptor usedModel;
        volatile Throwable error;
        volatile boolean producedEvent;
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        @Override
        public synchronized void onEvent(ChatEvent event) {
            if (done.isDone()) return;
            producedEvent = true;
            if (event instanceof ChatEvent.ContentDelta d) {
                synchronized (text) {
                    text.append(d.text());
                }
            } else if (event instanceof ChatEvent.ReasoningDelta d) {
                if (reasoningSink != null) {
                    reasoningSink.accept(d.text());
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
        public synchronized void onComplete(ModelDescriptor usedModel, Usage usage) {
            if (done.isDone()) return;
            if (this.usedModel == null) {
                this.usedModel = usedModel;
            }
            if (usage != null) {
                this.usage = usage;
            }
            done.complete(null);
        }

        @Override
        public synchronized void onError(Throwable t) {
            if (done.isDone()) return;
            this.error = t;
            done.complete(null);
        }

        /** 阻塞至本轮终态；超时会关闭底层调用并把错误置为超时归类。 */
        void await(long wallMs, Runnable cancelAction) {
            try {
                done.get(wallMs, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                onError(com.hiox.model.provider.ProviderFailure.of(
                        com.hiox.model.provider.ProviderFailure.Kind.CONNECT,
                        "engine-watchdog", "round deadline exceeded"));
                cancelAction.run();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                onError(new RuntimeException("engine interrupted", ie));
                cancelAction.run();
            } catch (java.util.concurrent.ExecutionException ee) {
                onError(ee.getCause() == null ? ee : ee.getCause());
            }
        }

        String textSafe() {
            synchronized (text) {
                return text.toString();
            }
        }
    }
}
