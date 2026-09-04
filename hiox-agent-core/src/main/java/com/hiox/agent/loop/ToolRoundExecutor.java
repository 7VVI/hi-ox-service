package com.hiox.agent.loop;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.dto.Attachment;
import com.hiox.agent.dto.Citation;
import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.hook.ToolHook;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.session.ClarifyPending;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.tool.SandboxedToolExecutor;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.common.Json;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.ChatMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 工具轮执行器（单一职责）：把模型一轮 {@code tool_calls} 变成协议配对的
 * (uses, observations) + 控制流信号（澄清/转人工短路）。
 *
 * <p>控制流约定：{@code ask_clarify} / {@code transfer_human} 不走沙箱，
 * 拦截后短路其后的调用；{@code skill} 由 {@link SkillLoadHandler} 接管，
 * 观察文本只回占位符。</p>
 *
 * <p>并行编排：控制流工具之前的调用批次若全部是 parallelSafe 只读工具且 ≥2 个，
 * 则虚拟线程并发执行（各自受沙箱超时/并发闸门约束），事件按调用顺序确定性播报；
 * 含任何有副作用/控制流工具的批次保持串行。</p>
 */
final class ToolRoundExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolRoundExecutor.class);

    private final ToolRegistry tools;
    private final SandboxedToolExecutor sandbox;
    private final ExtensionRegistry registry;
    private final SkillLoadHandler skillLoader;
    private final ClarifySupport clarify;
    private final EventChannel events;

    ToolRoundExecutor(ToolRegistry tools, SandboxedToolExecutor sandbox,
                      ExtensionRegistry registry, SkillLoadHandler skillLoader,
                      ClarifySupport clarify, EventChannel events) {
        this.tools = tools;
        this.sandbox = sandbox;
        this.registry = registry;
        this.skillLoader = skillLoader;
        this.clarify = clarify;
        this.events = events;
    }

    /** 一轮工具调用的结果：uses/observations 已按序配对；clarify/transferHuman 短路标志。 */
    record RoundOutcome(List<ChatMessage.ToolUse> uses,
                        List<ChatMessage> observations,
                        ClarifyPending clarify,
                        boolean transferHuman) {
    }

    /**
     * 执行一轮工具调用。uses 与 observations 严格按调用顺序配对（协议要求）。
     *
     * @param remainingMs 回合剩余墙钟，作为并行批次的整体截止时间
     */
    RoundOutcome execute(TurnContext t, List<ChatEvent.ToolCallReady> toolCalls,
                         int round, long remainingMs) {
        List<ChatMessage.ToolUse> uses = new ArrayList<>();
        List<ChatMessage> observations = new ArrayList<>();
        ClarifyPending clarifyPending = null;
        boolean transferHuman = false;

        // ---- 可执行批次：控制流工具短路之前的所有调用
        List<Pending> batch = new ArrayList<>();
        for (int i = 0; i < toolCalls.size(); i++) {
            ChatEvent.ToolCallReady tc = toolCalls.get(i);
            // 优先回传模型流里的原始 tool_call id（DeepSeek 等对 id 校验严格）；
            // 个别供应商不下发 id 时退回引擎自造 id 保证协议内配对
            String callId = (tc.id() == null || tc.id().isBlank())
                    ? "c" + round + "_" + i : tc.id();
            uses.add(new ChatMessage.ToolUse(callId, tc.name(), tc.argsJson()));

            if ("ask_clarify".equals(tc.name())) {
                clarifyPending = clarify.parseAskArgs(tc.argsJson());
                break;
            }
            if ("skill".equals(tc.name())) {
                // 渐进披露第二层：正文以伪装 user 消息追加进上下文（持久化），
                // 工具结果只回占位符——与 Claude Code 的 Skill 语义一致
                observations.add(ChatMessage.tool(callId, skillLoader.load(t, tc.argsJson())));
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
                ? executeParallel(t, batch, remainingMs)
                : executeSequential(t, batch);
        for (int i = 0; i < batch.size(); i++) {
            observations.add(ChatMessage.tool(batch.get(i).callId(), results.get(i)));
        }
        return new RoundOutcome(uses, observations, clarifyPending, transferHuman);
    }

    // ------------------------------------------------------------- 批次编排

    private List<String> executeSequential(TurnContext t, List<Pending> batch) {
        return batch.stream()
                .map(p -> executeTool(t, p.tc(), directSink(t.sid)).observation())
                .toList();
    }

    /**
     * 并行执行：先按调用顺序播报 started（工具确实同时开始），随后各自在虚拟线程运行
     * （沙箱内含独立超时与并发闸门），全部结束后按调用顺序回放 finished/附件/引用事件——
     * 事件顺序确定，观察文本与 callId 严格配对。
     */
    private List<String> executeParallel(TurnContext t, List<Pending> batch, long remainingMs) {
        log.info("[tools] parallel tool batch x{}: {}", batch.size(),
                batch.stream().map(p -> p.tc().name()).toList());
        for (Pending p : batch) {
            emit(t.sid, new AgentEvent.ToolStatus(p.tc().name(), "started", null, null));
        }
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(remainingMs, 1000));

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
    private ToolRun executeTool(TurnContext t, ChatEvent.ToolCallReady tc, ToolEventSink sink) {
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
                    log.info("[tools] tool '{}' denied by hook '{}'", tc.name(), hook.name());
                    return ToolRun.of(before.denialObservation());
                }
            } catch (Exception e) {
                log.warn("[tools] hook '{}' beforeTool failed on '{}': {}", hook.name(), tc.name(), e.toString());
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
                res.attachments().forEach(att -> TurnOutputFinalizer.rememberEntity(t.state, att));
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
                log.warn("[tools] hook '{}' afterTool failed on '{}': {}", hook.name(), tc.name(), e.toString());
            }
        }
        return new ToolRun(observation, sink.events());
    }

    // ------------------------------------------------------------- 事件出口与载体

    private void emit(String sid, AgentEvent event) {
        events.dispatch(sid, event);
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
    private ToolEventSink directSink(String sid) {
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
}
