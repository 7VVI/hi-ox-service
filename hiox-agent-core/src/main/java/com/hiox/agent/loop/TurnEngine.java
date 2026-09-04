package com.hiox.agent.loop;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.context.ContextAssembler;
import com.hiox.agent.context.SystemPromptAssembler;
import com.hiox.agent.context.SystemPrompts;
import com.hiox.agent.dto.Attachment;
import com.hiox.agent.dto.Citation;
import com.hiox.agent.dto.ClarifyOption;
import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.finalize.PlaceholderResolver;
import com.hiox.agent.hook.ToolHook;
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
 *
 * 代码结构（每段一个职责，单方法 ≤100 行）：
 *   handle → runTurn（骨架）→ prepareTurn（准备/路由）→ runAgentLoop（AGENT 状态机）
 *   → callModel / handleRoundFailure / executeToolCalls / finishByText → settleTurn（收尾）。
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
    private final SystemPromptAssembler promptAssembler;
    private final com.hiox.agent.skill.SkillRegistry skills;

    public TurnEngine(SessionRepository sessions, EventChannel events, ChatModelClient modelChain,
                      ToolRegistry tools, SandboxedToolExecutor sandbox,
                      PreprocessPipeline pipeline, ExtensionRegistry registry, Policies policies) {
        this(sessions, events, modelChain, tools, sandbox, pipeline, registry, policies,
                com.hiox.agent.skill.SkillRegistry.empty());
    }

    public TurnEngine(SessionRepository sessions, EventChannel events, ChatModelClient modelChain,
                      ToolRegistry tools, SandboxedToolExecutor sandbox,
                      PreprocessPipeline pipeline, ExtensionRegistry registry, Policies policies,
                      com.hiox.agent.skill.SkillRegistry skills) {
        this.sessions = sessions;
        this.events = events;
        this.modelChain = modelChain;
        this.tools = tools;
        this.sandbox = sandbox;
        this.pipeline = pipeline;
        this.registry = registry;
        this.policies = policies == null ? Policies.defaults() : policies;
        this.assembler = new ContextAssembler(this.policies.inputTokenBudget());
        this.promptAssembler = new SystemPromptAssembler();
        this.skills = skills == null ? com.hiox.agent.skill.SkillRegistry.empty() : skills;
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
            // 重新生成：先丢弃最后一轮问答（内存+持久化），旧回答不再进入本轮上下文
            if (input.regenerate() && state.dropLastTurn()) {
                sessions.save(state);
                log.info("[turn] regenerate: session {} 最后一轮已丢弃", sessionId);
            }
            runTurn(new Turn(state, input));
        } finally {
            sessions.unlockTurn(sessionId);
        }
    }

    // ---------------------------------------------------------------- 回合骨架

    /** 回合骨架：开事件 → 准备（可短路）→ AGENT 循环 → 收尾；任何异常都翻译成降级闭环。 */
    private void runTurn(Turn t) {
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
    private boolean prepareTurn(Turn t) {
        String effectiveQuery = resolveClarifyAnswerToQuery(t.state, t.input);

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
    private void ensureSkillListing(Turn t) {
        if (t.state.skillListing() != null) {
            return;
        }
        t.state.setSkillListing(skills.listing());
    }

    /**
     * 稳定前缀组装：system=纯静态三档（逐轮字节不变）→ 技能目录（会话级固定）→
     * 近期历史 → 追加式注入消息（会话状态/证据对）→ 本次用户消息。
     * 除尾部追加外无任何中间插入。本轮注入消息随轮持久化（rememberTurn），
     * 重放时停留在自己轮次的位置。
     */
    private List<ChatMessage> buildStablePrefix(Turn t) {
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
    private boolean runAgentLoop(Turn t) {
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
            ToolRoundOutcome outcome = executeToolCalls(t, run, round);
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
    private RoundRun callModel(Turn t, long remainingMs) {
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
    private boolean handleRoundFailure(Turn t, RoundRun run) {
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

    /**
     * 执行一轮工具调用。uses 与 observations 严格按调用顺序配对（协议要求）；
     * ask_clarify / transfer_human 不走沙箱，直接短路回合控制流（其后调用不执行）。
     *
     * <p>并行编排：首个控制流工具之前的调用批次若全部是 parallelSafe 只读工具且 ≥2 个，
     * 则虚拟线程并发执行（各自受沙箱超时/并发闸门约束），事件按调用顺序确定性播报；
     * 含任何有副作用/控制流工具的批次保持串行。</p>
     */
    private ToolRoundOutcome executeToolCalls(Turn t, RoundRun run, int round) {
        List<ChatMessage.ToolUse> uses = new ArrayList<>();
        List<ChatMessage> observations = new ArrayList<>();
        ClarifyPending clarify = null;
        boolean transferHuman = false;

        // ---- 可执行批次：控制流工具短路之前的所有调用
        List<Pending> batch = new ArrayList<>();
        for (int i = 0; i < run.toolCalls.size(); i++) {
            ChatEvent.ToolCallReady tc = run.toolCalls.get(i);
            // 优先回传模型流里的原始 tool_call id（DeepSeek 等对 id 校验严格）；
            // 个别供应商不下发 id 时退回引擎自造 id 保证协议内配对
            String callId = (tc.id() == null || tc.id().isBlank())
                    ? "c" + round + "_" + i : tc.id();
            uses.add(new ChatMessage.ToolUse(callId, tc.name(), tc.argsJson()));

            if ("ask_clarify".equals(tc.name())) {
                clarify = parseClarifyArgs(tc.argsJson());
                break;
            }
            if ("skill".equals(tc.name())) {
                // 渐进披露第二层：正文以伪装 user 消息追加进上下文（持久化），
                // 工具结果只回占位符——与 Claude Code 的 Skill 语义一致
                observations.add(ChatMessage.tool(callId, loadSkill(t, tc.argsJson())));
                continue;
            }
            if ("transfer_human".equals(tc.name())) {
                transferHuman = true;
                observations.add(ChatMessage.tool(callId, "{\"result\":\"transferring_to_human\"}"));
                break;
            }
            batch.add(new Pending(callId, tc));
        }

        boolean parallel = batch.size() >= 2 && batch.stream()
                .allMatch(p -> tools.isParallelSafe(p.tc().name()));
        List<String> results = parallel
                ? executeParallel(t, batch)
                : executeSequential(t, batch);
        for (int i = 0; i < batch.size(); i++) {
            observations.add(ChatMessage.tool(batch.get(i).callId(), results.get(i)));
        }
        return new ToolRoundOutcome(uses, observations, clarify, transferHuman);
    }

    private List<String> executeSequential(Turn t, List<Pending> batch) {
        return batch.stream()
                .map(p -> executeTool(t, p.tc(), turnSink(t.sid)).observation())
                .toList();
    }

    /**
     * 并行执行：先按调用顺序播报 started（工具确实同时开始），随后各自在虚拟线程运行
     * （沙箱内含独立超时与并发闸门），全部结束后按调用顺序回放 finished/附件/引用事件——
     * 事件顺序确定，观察文本与 callId 严格配对。
     */
    private List<String> executeParallel(Turn t, List<Pending> batch) {
        log.info("[turn] parallel tool batch x{}: {}", batch.size(),
                batch.stream().map(p -> p.tc().name()).toList());
        for (Pending p : batch) {
            emit(t.sid, new AgentEvent.ToolStatus(p.tc().name(), "started", null, null));
        }
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(remainingMs(t.startNanos), 1000));

        var runs = new ToolRun[batch.size()];
        try (var exec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<ToolRun>>(batch.size());
            for (Pending p : batch) {
                futures.add(exec.submit(() -> executeTool(t, p.tc(), new BufferingToolSink())));
            }
            for (int i = 0; i < futures.size(); i++) {
                long remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                try {
                    runs[i] = futures.get(i).get(Math.max(remainMs, 1), TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException te) {
                    futures.get(i).cancel(true);
                    runs[i] = ToolRun.timeout(batch.get(i).tc().name());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    runs[i] = ToolRun.timeout(batch.get(i).tc().name());
                } catch (java.util.concurrent.ExecutionException ee) {
                    runs[i] = ToolRun.timeout(batch.get(i).tc().name());
                }
            }
        }
        List<String> out = new ArrayList<>(runs.length);
        for (ToolRun r : runs) {
            r.events().forEach(ev -> emit(t.sid, ev)); // 按调用顺序回放各自事件
            out.add(r.observation());
        }
        return out;
    }

    /**
     * 常规工具执行：Hook 前置（改写参数/拦截）→ 沙箱 → 生命周期与附件/引用事件 → Hook 后置（观察文本变换）。
     * Hook 抛异常按放行/原样处理——扩展点故障不允许拖垮回合。事件播报经 {@link ToolEventSink}，
     * 串行路径直发、并行路径缓冲后按序回放。
     */
    private ToolRun executeTool(Turn t, ChatEvent.ToolCallReady tc, ToolEventSink sink) {
        String argsJson = tc.argsJson();
        ToolHook.ToolCall call = new ToolHook.ToolCall(t.sid, t.turnId, tc.name(), argsJson);

        // —— 前置 Hook：按 priority 升序；任一拦截即跳过沙箱（不产生工具事件），拦截文本回灌模型
        for (ToolHook hook : registry.all(ToolHook.class)) {
            if (!hook.matches(tc.name())) {
                continue;
            }
            try {
                ToolHook.Before before = hook.beforeTool(call);
                if (before.rewrittenArgsJson() != null) {
                    argsJson = before.rewrittenArgsJson();
                    call = new ToolHook.ToolCall(t.sid, t.turnId, tc.name(), argsJson);
                }
                if (before.denied()) {
                    log.info("[turn] tool '{}' denied by hook '{}'", tc.name(), hook.name());
                    return ToolRun.of(before.denialObservation());
                }
            } catch (Exception e) {
                log.warn("[turn] hook '{}' beforeTool failed on '{}': {}", hook.name(), tc.name(), e.toString());
            }
        }

        sink.started(tc.name());
        long t0 = System.currentTimeMillis();
        var ctx = ToolContext.of(t.sid, t.turnId, t.state);
        var outcome = sandbox.execute(ctx, tc.name(),
                argsJson == null || argsJson.isBlank()
                        ? Json.MAPPER.createObjectNode()
                        : Json.readTree(argsJson));
        long durMs = System.currentTimeMillis() - t0;
        sink.finished(tc.name(), durMs, outcome.ok() ? "finished" : "failed",
                outcome.ok() ? null : outcome.errorDetail());

        if (outcome.ok()) {
            var res = outcome.result();
            if (!res.attachments().isEmpty()) {
                res.attachments().forEach(att -> rememberEntity(t.state, att));
                sink.attachments(res.attachments());
            }
            if (!res.citations().isEmpty()) {
                sink.citations(res.citations());
            }
        }
        String observation = SandboxedToolExecutor.observationFor(tc.name(), outcome);

        // —— 后置 Hook：改写后的观察文本才是模型实际看到的
        for (ToolHook hook : registry.all(ToolHook.class)) {
            if (!hook.matches(tc.name())) {
                continue;
            }
            try {
                observation = hook.afterTool(call, observation);
            } catch (Exception e) {
                log.warn("[turn] hook '{}' afterTool failed on '{}': {}", hook.name(), tc.name(), e.toString());
            }
        }
        return new ToolRun(observation, sink.events());
    }

    /**
     * skill 工具的引擎特殊处理：技能正文以伪装 user 消息追加进上下文（持久化，
     * 重放停在原位），工具结果只回"正在启动"占位符——正文不占 tool result。
     */
    private String loadSkill(Turn t, String argsJson) {
        String name = "";
        try {
            name = Json.MAPPER.readTree(argsJson == null || argsJson.isBlank()
                    ? "{}" : argsJson).path("name").asText("");
        } catch (Exception e) {
            log.warn("[turn] skill 参数解析失败: {}", e.toString());
        }
        String content = skills.contentMessage(name);
        if (content == null) {
            return "[skill] 没有名为 '" + name + "' 的技能。请核对可用技能目录中的名称后再试。";
        }
        var contentMsg = ChatMessage.user(content);
        t.convo.append(contentMsg);
        t.injectedContents.add(contentMsg);
        log.info("[turn] skill '{}' loaded into context", name);
        return "正在启动 Skill: " + name;
    }

    /** 纯文本终答：整段生成完毕后按句分片回放（保留流式观感）。 */
    private void finishByText(Turn t, RoundRun run) {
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
    private void settleTurn(Turn t) {
        String answer = t.answer.toString();
        if (!t.finishedByText) {
            answer += "\n\n[系统] 本轮处理步数已达上限，以上为目前能确认的信息。";
        }
        finalizeOutput(t.state, answer, t.pc);
        if (t.lastUsage != null) {
            emit(t.sid, new AgentEvent.UsageReported(t.usedModel.name(),
                    t.lastUsage.promptTokens(), t.lastUsage.completionTokens()));
        }
        rememberTurn(t, t.pc.rawText(), answer);
        complete(t.state, "stop");
    }

    /** 转人工话术 + 落历史 + 闭环（路由命中与工具触发共用）。一期无人工坐席：如实引导服务热线。 */
    private void cannedHumanHandoff(Turn t, String userText) {
        String canned = promptAssembler.transferHumanCanned();
        emit(t.sid, new AgentEvent.DeltaText(canned));
        rememberTurn(t, userText, canned);
        complete(t.state, "human_handoff");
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
                String query = label + (hint == null || hint.isBlank() ? "" : " (" + hint + ")");
                if (input.text() != null && !input.text().isBlank()) {
                    query += "\n补充：" + input.text().strip();
                }
                return query;
            }
        }
        return input.text() == null ? "" : input.text();
    }

    private void rememberTurn(Turn t, String user, String assistant) {
        t.state.addTurn(user, assistant, events.currentSeq(t.sid), t.injectedContents);
        sessions.save(t.state);
    }

    /** 兜底选项特征：澄清界面自带自由输入行，"其他/不确定"类选项与之重复。 */
    private static final java.util.regex.Pattern CATCHALL_OPTION = java.util.regex.Pattern.compile(
            "其他|其它|不确定|不知道|other|unknown|not\\s*sure", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** ask_clarify 工具参数 → 挂起的澄清请求。 */
    private ClarifyPending parseClarifyArgs(String argsJson) {
        List<ClarifyOption> options = new ArrayList<>();
        String question = "能否具体说明一下您的问题？";
        try {
            var root = Json.MAPPER.readTree(argsJson == null || argsJson.isBlank() ? "{}" : argsJson);
            question = root.path("question").asText(question);
            int i = 1;
            for (var o : root.path("options")) {
                String label = o.path("label").asText("");
                if (CATCHALL_OPTION.matcher(label).find()) {
                    log.info("[turn] 丢弃澄清兜底选项 '{}'（自由输入行已覆盖）", label);
                    continue;
                }
                options.add(new ClarifyOption(
                        o.path("id").asText(String.valueOf(i)),
                        label,
                        o.hasNonNull("hint") ? o.get("hint").asText() : null));
                i++;
            }
        } catch (Exception e) {
            log.warn("[turn] ask_clarify 参数解析失败，使用默认话术: {}", e.toString());
        }
        return new ClarifyPending(question, options, true);
    }

    private void returnWithClarify(Turn t, String userPreview, ClarifyPending pending) {
        emit(t.sid, new AgentEvent.ClarifyRequested(pending.question(), pending.options()));
        t.state.setPendingClarify(pending);
        rememberTurn(t, userPreview, "[向用户澄清] " + pending.question());
        complete(t.state, "clarify");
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
            return "AI 服务暂时全部繁忙。您可以稍后再试。";
        }
        return "服务出现波动，本条回答未能完成。请稍后重试。";
    }

    private static String ellipsis(String s, int max) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    // ------------------------------------------------------------------
    // 回合上下文与消息序列

    /** 单回合执行上下文：贯穿 prepare → AGENT 循环 → 收尾。 */
    private final class Turn {
        final SessionState state;
        final UserInput input;
        final String sid;
        final String turnId;
        final long startNanos = System.nanoTime();
        final StringBuilder answer = new StringBuilder();

        PreprocessContext pc;
        String effectiveQuery;
        Conversation convo;
        ModelDescriptor usedModel;
        Usage lastUsage;
        boolean finishedByText;
        /** 本轮发给模型的注入消息（稳定前缀构建与 skill 加载时捕获），随轮持久化用于重放。 */
        List<ChatMessage> injectedContents = new ArrayList<>();

        Turn(SessionState state, UserInput input) {
            this.state = state;
            this.input = input;
            this.sid = state.id();
            this.turnId = com.hiox.common.Ids.id("t");
            this.usedModel = modelChain.descriptor();
        }
    }

    /**
     * 与模型对话的消息序列（协议契约）：
     * <ul>
     *   <li>构造时一次性给定<b>稳定前缀</b>——系统提示词 → 近期历史 → 本次用户消息，
     *       此后前缀不可变；工具定义不在此列，作为请求体固定字段随每次请求下发，同为不变量；</li>
     *   <li>轮内演进只允许 {@code append}（assistant.tool_calls → tool 观察 → …），
     *       绝不前插/改写——供应商（如 DeepSeek）对消息顺序与 tool_call 配对校验严格。</li>
     * </ul>
     */
    private static final class Conversation {
        private final List<ChatMessage> messages;

        Conversation(List<ChatMessage> stablePrefix) {
            this.messages = new ArrayList<>(stablePrefix);
        }

        void append(ChatMessage message) {
            messages.add(message);
        }

        void appendAll(List<ChatMessage> more) {
            messages.addAll(more);
        }

        /** 每次请求发出的只读快照。 */
        List<ChatMessage> snapshot() {
            return List.copyOf(messages);
        }
    }

    /** 一轮工具调用的结果：uses/observations 已按序配对；clarify/transferHuman 短路标志。 */
    private record ToolRoundOutcome(List<ChatMessage.ToolUse> uses,
                                    List<ChatMessage> observations,
                                    ClarifyPending clarify,
                                    boolean transferHuman) {
    }

    /** 批次中的一个待执行调用：协议配对用的 callId + 原始调用。 */
    private record Pending(String callId, ChatEvent.ToolCallReady tc) {
    }

    /** 单个工具执行结果：观察文本 + 该工具产生的待播报事件（串行路径为空，直发）。 */
    private record ToolRun(String observation, List<AgentEvent> events) {

        static ToolRun of(String observation) {
            return new ToolRun(observation, List.of());
        }

        /** 并行批次整体超时的兜底观察（与沙箱超时话术一致）。 */
        static ToolRun timeout(String toolName) {
            return new ToolRun(SandboxedToolExecutor.observationFor(toolName,
                    SandboxedToolExecutor.Outcome.failed(
                            SandboxedToolExecutor.Status.TIMEOUT, "并行批次截止时间已到")), List.of());
        }
    }

    /** 工具生命周期事件出口：串行路径直发客户端（events 恒空）；并行路径缓冲后由编排方按序回放。 */
    private interface ToolEventSink {

        void started(String tool);

        void finished(String tool, Long durMs, String state, String errorDetail);

        void attachments(List<Attachment> items);

        void citations(List<Citation> refs);

        /** 直发出口返回空列表；缓冲出口返回记录的全部事件。 */
        List<AgentEvent> events();
    }

    /** 直发出口：事件即时推给客户端（串行路径）。 */
    private ToolEventSink turnSink(String sid) {
        return new ToolEventSink() {
            @Override
            public void started(String tool) {
                emit(sid, new AgentEvent.ToolStatus(tool, "started", null, null));
            }

            @Override
            public void finished(String tool, Long durMs, String state, String errorDetail) {
                emit(sid, new AgentEvent.ToolStatus(tool, state, durMs, errorDetail));
            }

            @Override
            public void attachments(List<Attachment> items) {
                emit(sid, new AgentEvent.AttachmentPushed(List.copyOf(items)));
            }

            @Override
            public void citations(List<Citation> refs) {
                emit(sid, new AgentEvent.CitationListed(List.copyOf(refs)));
            }

            @Override
            public List<AgentEvent> events() {
                return List.of();
            }
        };
    }

    /** 缓冲出口：并行执行时事件先记录（started 由编排方统一播报，此处跳过），完成后按序回放。 */
    private static final class BufferingToolSink implements ToolEventSink {

        private final List<AgentEvent> events = new ArrayList<>();

        @Override
        public void started(String tool) {
            // 并行批次开始前由编排方统一播报，避免重复
        }

        @Override
        public void finished(String tool, Long durMs, String state, String errorDetail) {
            events.add(new AgentEvent.ToolStatus(tool, state, durMs, errorDetail));
        }

        @Override
        public void attachments(List<Attachment> items) {
            events.add(new AgentEvent.AttachmentPushed(List.copyOf(items)));
        }

        @Override
        public void citations(List<Citation> refs) {
            events.add(new AgentEvent.CitationListed(List.copyOf(refs)));
        }

        @Override
        public List<AgentEvent> events() {
            return events;
        }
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