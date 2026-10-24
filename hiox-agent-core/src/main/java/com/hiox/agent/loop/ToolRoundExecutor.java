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
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.SandboxedToolExecutor;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.common.Json;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.AgentMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 工具轮执行器（单一职责）：把模型一轮 {@code tool_calls} 变成协议配对的
 * (uses, observations) + 控制流信号（澄清/转人工短路）。
 *
 * <p>控制流约定：{@code ask_clarify} / {@code transfer_human} 不走沙箱，
 * 拦截后短路其后的调用；{@code skill} 由 {@link SkillLoadHandler} 接管，
 * 观察文本只回占位符。</p>
 *
 * <p>执行采用「并行执行的三阶段设计」，不管哪一步失败，最终产物都是同一种东西——
 * 与调用顺序配对的观察文本（AgentMessage.tool），没有任何错误以异常形式逃出管道：</p>
 * <ol>
 *   <li><b>准备（顺序执行）</b>：工具存在性 → 参数解析垫片（坏 JSON 容错）→
 *       Schema 必填/类型校验 → 前置 Hook（改写/拦截）。任一步失败即产出错误观察，
 *       该调用不进入执行阶段；准备必须顺序的原因是 Hook 可能改写共享状态；</li>
 *   <li><b>执行（并行）</b>：只有沙箱内 tool.execute() 真正并行（一票否决：
 *       批次中任一工具非 parallelSafe 即整批串行），各自受沙箱超时/并发闸门约束；</li>
 *   <li><b>事件与产物（有序）</b>：finished 事件按完成先后即时播报，附件/引用与
 *       观察文本严格按调用顺序回放/配对（模型依赖调用顺序排列结果消息）。</li>
 * </ol>
 */
final class ToolRoundExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolRoundExecutor.class);

    private final ToolRegistry tools;
    private final SandboxedToolExecutor sandbox;
    private final ExtensionRegistry registry;
    private final SkillLoadHandler skillLoader;
    private final ClarifySupport clarify;
    private final EventChannel events;
    private final com.hiox.agent.context.ContextManager contextManager;

    ToolRoundExecutor(ToolRegistry tools, SandboxedToolExecutor sandbox,
                      ExtensionRegistry registry, SkillLoadHandler skillLoader,
                      ClarifySupport clarify, EventChannel events,
                      com.hiox.agent.context.ContextManager contextManager) {
        this.tools = tools;
        this.sandbox = sandbox;
        this.registry = registry;
        this.skillLoader = skillLoader;
        this.clarify = clarify;
        this.events = events;
        this.contextManager = contextManager;
    }

    /** 一轮工具调用的结果：uses/observations 已按序配对；clarify/transferHuman 短路标志。 */
    record RoundOutcome(List<AgentMessage.ToolUse> uses,
                        List<AgentMessage> observations,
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
        List<AgentMessage.ToolUse> uses = new ArrayList<>();
        List<AgentMessage> observations = new ArrayList<>();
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
            uses.add(new AgentMessage.ToolUse(callId, tc.name(), tc.argsJson()));

            if ("ask_clarify".equals(tc.name())) {
                clarifyPending = clarify.parseAskArgs(tc.argsJson());
                break;
            }
            if ("skill".equals(tc.name())) {
                // 渐进披露第二层：正文以伪装 user 消息追加进上下文（持久化），
                // 工具结果只回占位符——与 Claude Code 的 Skill 语义一致
                observations.add(AgentMessage.tool(callId, skillLoader.load(t, tc.argsJson())));
                continue;
            }
            if ("transfer_human".equals(tc.name())) {
                transferHuman = true;
                observations.add(AgentMessage.tool(callId, "{\"result\":\"transferring_to_human\"}"));
                break;
            }
            batch.add(new Pending(callId, tc));
        }

        // ============================================================
        // 阶段 1 —— 准备（顺序）：存在性 → 参数垫片解析 → Schema 校验 → 前置 Hook。
        // 任一步失败产出错误观察（与执行失败的观察同构），该调用不进入执行阶段。
        // ============================================================
        ToolRun[] runs = new ToolRun[batch.size()];
        List<Prepared> prepared = new ArrayList<>(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            Prepared ready = prepare(t, i, batch.get(i));
            if (ready.failureObservation() != null) {
                runs[i] = ToolRun.of(ready.failureObservation());
                tracePrepareFailure(t, ready);
            } else {
                prepared.add(ready);
            }
        }

        // ============================================================
        // 阶段 2 —— 执行：只有 tool.execute() 真正运行。一票否决并行判定：
        // 就绪调用 ≥2 且全部 parallelSafe 才并行，否则整批串行（宁可多等，不可出错）。
        // ============================================================
        if (!prepared.isEmpty()) {
            boolean parallel = prepared.size() >= 2 && prepared.stream()
                    .allMatch(p -> tools.isParallelSafe(p.tc().name()));
            if (parallel) {
                executeParallel(t, prepared, runs, remainingMs);
            } else {
                executeSequential(t, prepared, runs);
            }
        }

        // ============================================================
        // 阶段 3 —— 产物有序：观察文本（及其附件/引用事件）严格按调用顺序配对回放。
        // ============================================================
        for (int i = 0; i < batch.size(); i++) {
            ToolRun r = runs[i];
            if (r != null && !r.events().isEmpty()) {
                r.events().forEach(ev -> emit(t.sid, ev));
            }
            observations.add(AgentMessage.tool(batch.get(i).callId(), r.observation()));
            if (r.observation().startsWith("[外置结果 reference=")) {
                String reference = r.observation().split("\n", 2)[0];
                t.injectedContents.add(com.hiox.agent.context.ContextText.memory(
                        "历史工具 " + batch.get(i).tc().name() + " 的结果索引：" + reference));
            }
        }
        return new RoundOutcome(uses, observations, clarifyPending, transferHuman);
    }

    // ------------------------------------------------------------- 阶段 1：准备

    /**
     * 顺序准备一个调用：工具存在性 → 参数垫片解析 → Schema 必填/类型校验 → 前置 Hook。
     * 失败时 {@code failureObservation} 非空（已是模型可读的统一产物）。
     */
    private Prepared prepare(TurnContext t, int batchIndex, Pending p) {
        ChatEvent.ToolCallReady tc = p.tc();
        var registered = tools.find(tc.name());
        if (registered.isEmpty()) {
            log.info("[tools] unknown tool '{}', skipped before execution", tc.name());
            return Prepared.failed(p, SandboxedToolExecutor.observationFor(tc.name(),
                    SandboxedToolExecutor.Outcome.failed(SandboxedToolExecutor.Status.NOT_FOUND, null)));
        }

        // 参数解析垫片：剥代码围栏 / 双重编码二次解析；坏 JSON 在准备期拦截，不进执行阶段
        JsonNode args = parseArgsShim(tc.argsJson());
        if (args == null) {
            return Prepared.failed(p, SandboxedToolExecutor.observationFor(tc.name(),
                    SandboxedToolExecutor.Outcome.failed(SandboxedToolExecutor.Status.INVALID_ARGS,
                            "参数不是合法 JSON（可能是生成截断），请修正后重试")));
        }

        var schema = registered.orElseThrow().spec().parametersSchema();
        var missing = JsonSchemaBuilder.missingRequired(args, schema);
        if (!missing.isEmpty()) {
            return Prepared.failed(p, SandboxedToolExecutor.observationFor(tc.name(),
                    SandboxedToolExecutor.Outcome.failed(SandboxedToolExecutor.Status.INVALID_ARGS,
                            "参数缺少必填字段: " + String.join(",", missing))));
        }
        var typeBad = JsonSchemaBuilder.typeMismatches(args, schema);
        if (!typeBad.isEmpty()) {
            return Prepared.failed(p, SandboxedToolExecutor.observationFor(tc.name(),
                    SandboxedToolExecutor.Outcome.failed(SandboxedToolExecutor.Status.INVALID_ARGS,
                            "参数类型不符: " + String.join("; ", typeBad))));
        }

        // 前置 Hook（可能改写参数/拦截）：改写后需重新解析，解析失败同样在准备期拦截
        String argsJson = tc.argsJson();
        for (ToolHook hook : registry.all(ToolHook.class)) {
            if (!hook.matches(tc.name())) {
                continue;
            }
            try {
                ToolHook.ToolCall call = new ToolHook.ToolCall(t.sid, t.turnId, tc.name(), argsJson);
                ToolHook.Before before = hook.beforeTool(call);
                if (before.rewrittenArgsJson() != null) {
                    argsJson = before.rewrittenArgsJson();
                    JsonNode rewritten = parseArgsShim(argsJson);
                    if (rewritten == null) {
                        return Prepared.failed(p, SandboxedToolExecutor.observationFor(tc.name(),
                                SandboxedToolExecutor.Outcome.failed(SandboxedToolExecutor.Status.INVALID_ARGS,
                                        "Hook 改写后的参数不是合法 JSON")));
                    }
                    args = rewritten;
                }
                if (before.denied()) {
                    log.info("[tools] tool '{}' denied by hook '{}'", tc.name(), hook.name());
                    return Prepared.failed(p, before.denialObservation());
                }
            } catch (Exception e) {
                log.warn("[tools] hook '{}' beforeTool failed on '{}': {}",
                        hook.name(), tc.name(), e.toString());
            }
        }
        return Prepared.ready(batchIndex, p, args, argsQuerySummary(args));
    }

    /**
     * 参数中的检索关键字摘要（时间线第一行）：query/keyword/q 字段按空白与常见分隔符切词，
     * 多个关键字以「 | 」连接（如 {@code HT-2000 | 续航 | 电池}）；无关键字字段则回落参数原文。
     */
    private static String argsQuerySummary(JsonNode args) {
        for (String f : new String[] { "query", "keyword", "q", "keywords" }) {
            String v = args.path(f).asText("");
            if (!v.isBlank()) {
                return keywordSummary(v);
            }
        }
        String raw = args.toString();
        return raw.length() > 80 ? raw.substring(0, 80) + "…" : raw;
    }

    /** 查询语句 → 关键字列表（按空白/标点切分、过滤 or/and 等连接词残留、去重、最多 6 个，以「 | 」连接）。 */
    private static String keywordSummary(String query) {
        var keywords = new java.util.LinkedHashSet<String>();
        for (String piece : query.split("[\\s,，、;；|/]+")) {
            String k = piece.trim();
            if (k.isEmpty() || CONNECTIVE_WORDS.contains(k.toLowerCase())) {
                continue; // 模型爱写「a or b」「A | B」，连接词不是关键词
            }
            keywords.add(k);
            if (keywords.size() >= 6) {
                break;
            }
        }
        String joined = keywords.isEmpty() ? query.trim() : String.join(" | ", keywords);
        return joined.length() > 80 ? joined.substring(0, 80) + "…" : joined;
    }

    /** 展示层停用词：中英文连接词/填充词（小写比对）。 */
    private static final java.util.Set<String> CONNECTIVE_WORDS = java.util.Set.of(
            "or", "and", "not", "the", "of", "for", "with", "to", "in", "on",
            "与", "或", "和", "及", "以及", "然后", "并且");


    /**
     * 参数解析垫片（prepareArguments）：剥 ```json 围栏、去首尾空白；
     * 双重编码（整段是字符串字面量）时二次解析。解析失败返回 null 交由统一产物兜底。
     */
    private static JsonNode parseArgsShim(String raw) {
        if (raw == null || raw.isBlank()) {
            return Json.MAPPER.createObjectNode();
        }
        String s = raw.trim();
        if (s.startsWith("```")) {
            s = s.replaceFirst("^```[a-zA-Z]*\\s*", "");
            int fence = s.lastIndexOf("```");
            if (fence >= 0) {
                s = s.substring(0, fence);
            }
            s = s.trim();
        }
        JsonNode first = tryParseObject(s);
        if (first != null) {
            return first;
        }
        // 兼容垫片：模型把整个 JSON 又编码成了字符串字面量（双重编码）
        if (s.startsWith("\"") && s.endsWith("\"")) {
            JsonNode inner = tryParseObject(s.substring(1, s.length() - 1));
            return inner;
        }
        return null;
    }

    private static JsonNode tryParseObject(String s) {
        try {
            JsonNode n = Json.MAPPER.readTree(s);
            return n != null && n.isObject() ? n : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------- 阶段 2：执行

    private void executeSequential(TurnContext t, List<Prepared> prepared, ToolRun[] runs) {
        for (Prepared p : prepared) {
            runs[p.batchIndex()] = executePrepared(t, p, directSink(t.sid));
        }
    }

    /**
     * 并行执行：started 按调用顺序统一播报（工具确实同时开始），各自在虚拟线程运行
     * （沙箱内含独立超时与并发闸门）；finished 事件按完成先后即时播报；
     * 附件/引用事件缓冲，随观察文本在阶段 3 按调用顺序回放。
     */
    private void executeParallel(TurnContext t, List<Prepared> prepared,
                                 ToolRun[] runs, long remainingMs) {
        log.info("[tools] parallel tool batch x{}: {}", prepared.size(),
                prepared.stream().map(p -> p.tc().name()).toList());
        for (Prepared p : prepared) {
            emit(t.sid, p.startedStatus());
        }
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(remainingMs, 1000));

        try (var exec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<ToolRun>>(prepared.size());
            for (Prepared p : prepared) {
                futures.add(exec.submit(() -> executePrepared(t, p, bufferingSink(t.sid))));
            }
            for (int i = 0; i < futures.size(); i++) {
                Prepared p = prepared.get(i);
                long remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                try {
                    runs[p.batchIndex()] = futures.get(i).get(Math.max(remainMs, 1), TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException te) {
                    futures.get(i).cancel(true);
                    runs[p.batchIndex()] = ToolRun.timeout(p.tc().name());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    runs[p.batchIndex()] = ToolRun.timeout(p.tc().name());
                } catch (java.util.concurrent.ExecutionException ee) {
                    runs[p.batchIndex()] = ToolRun.timeout(p.tc().name());
                }
            }
        }
    }

    /**
     * 就绪调用的实际执行：沙箱（超时/并发闸门/异常翻译）→ 生命周期与附件/引用事件 →
     * 后置 Hook（观察文本变换）。Hook 抛异常按放行/原样处理——扩展点故障不允许拖垮回合。
     * 事件播报经 {@link ToolEventSink}：串行直发；并行 finished 直发（完成先后）、
     * 附件/引用缓冲（调用顺序）。
     */
    private ToolRun executePrepared(TurnContext t, Prepared p, ToolEventSink sink) {
        ChatEvent.ToolCallReady tc = p.tc();
        ToolHook.ToolCall call = new ToolHook.ToolCall(t.sid, t.turnId, tc.name(), tc.argsJson());
        // 工具 span 挂到当前 llm.call 下（并行执行时各线程各自 end，Track 内部已同步）
        var span = t.tracer.start(t.currentStepSpanId, "tool.execute", "TOOL",
                Map.of("tool", tc.name(), "args", previewArgs(tc.argsJson())));

        sink.started(new AgentEvent.ToolStatus(tc.name(), "started", null, null, p.query(), null));
        long t0 = System.currentTimeMillis();
        var ctx = ToolContext.of(t.sid, t.turnId, t.state, t.pc.workingText());
        var outcome = sandbox.execute(ctx, tc.name(), p.args());
        long durMs = System.currentTimeMillis() - t0;
        String observation = SandboxedToolExecutor.observationFor(tc.name(), outcome);
        String resultLine = resultSummary(observation);
        sink.finished(new AgentEvent.ToolStatus(tc.name(), outcome.ok() ? "finished" : "failed", durMs,
                outcome.ok() ? null : outcome.errorDetail(), p.query(), resultLine));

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
        Map<String, Object> spanMeta = new java.util.LinkedHashMap<>();
        spanMeta.put("resultChars", observation.length());
        spanMeta.put("attachments", outcome.ok() ? outcome.result().attachments().size() : 0);
        if (!outcome.ok()) {
            spanMeta.put("error", outcome.errorDetail());
        }
        span.end(t.tracer, outcome.ok() ? "OK" : "ERROR", spanMeta);

        // —— 后置 Hook：改写后的观察文本才是模型实际看到的
        for (ToolHook hook : registry.all(ToolHook.class)) {
            if (!hook.matches(tc.name())) {
                continue;
            }
            try {
                observation = hook.afterTool(call, observation);
            } catch (Exception e) {
                log.warn("[tools] hook '{}' afterTool failed on '{}': {}",
                        hook.name(), tc.name(), e.toString());
            }
        }
        t.rawToolResults.put(p.callId(), observation == null ? "" : observation);
        int inlineChars = Math.min(contextManager.policy().toolInlineChars(),
                tools.find(tc.name()).orElseThrow().policy().resultMaxChars());
        if (!"read_tool_result".equals(tc.name()) && !"recall_raw".equals(tc.name())) {
            observation = contextManager.externalize(t.sid, observation, inlineChars);
        }
        return new ToolRun(observation, sink.events());
    }

    /** 准备阶段失败的调用也留一条 ERROR span（与执行失败同构，便于追踪定位）。 */
    private void tracePrepareFailure(TurnContext t, Prepared ready) {
        var span = t.tracer.start(t.currentStepSpanId, "tool.prepare", "TOOL",
                Map.of("tool", ready.tc().name(), "args", previewArgs(ready.tc().argsJson())));
        span.end(t.tracer, "ERROR", Map.of("error", previewObs(ready.failureObservation())));
    }

    /**
     * 观察文本首行（结果摘要，用于 tool.status 与时间线）。
     * 剥掉「[工具名] 」前缀——时间线已用图标与标题表达来源，无需重复透出。
     */
    private static String firstLine(String text) {
        if (text == null) {
            return null;
        }
        String line = text.split("\\R", 2)[0].trim().replaceFirst("^\\[[^\\]]+\\]\\s*", "");
        return line.length() > 120 ? line.substring(0, 120) + "…" : line;
    }

    /**
     * 结果摘要（时间线第二行）：优先把「找到 N 条证据」规范为「找到 N 个结果」，
     * 无命中给出「未找到相关结果」，其余工具回落首行摘要。
     */
    private static String resultSummary(String observation) {
        if (observation == null || observation.isBlank()) {
            return null;
        }
        var found = java.util.regex.Pattern.compile("找到\\s*(\\d+)\\s*条证据").matcher(observation);
        if (found.find()) {
            return "找到 " + found.group(1) + " 个结果";
        }
        if (observation.contains("未找到有效证据")) {
            return "未找到相关结果";
        }
        // 失败/超时的系统提示过长，收敛为一行短文案
        if (observation.contains("超时不可用")) {
            return "检索超时，已跳过";
        }
        if (observation.contains("并发已达上限")) {
            return "服务繁忙，已跳过";
        }
        if (observation.contains("执行失败")) {
            return "执行失败，已跳过";
        }
        return firstLine(observation);
    }

    private static String previewArgs(String argsJson) {
        if (argsJson == null) {
            return "";
        }
        String one = argsJson.replaceAll("\\s+", " ").trim();
        return one.length() <= 200 ? one : one.substring(0, 200) + "…";
    }

    private static String previewObs(String obs) {
        if (obs == null) {
            return "";
        }
        String one = obs.replaceAll("\\s+", " ").trim();
        return one.length() <= 200 ? one : one.substring(0, 200) + "…";
    }

    // ------------------------------------------------------------- 事件出口与载体

    private void emit(String sid, AgentEvent event) {
        events.dispatch(sid, event);
    }

    /** 批次中的一个待执行调用：协议配对用的 callId + 原始调用。 */
    private record Pending(String callId, ChatEvent.ToolCallReady tc) {
    }

    /**
     * 阶段 1 的产物（二选一）：ready = 已通过全部准备的调用（参数树已解析，
     * batchIndex 指回批内位置）；failureObservation 非空 = 准备失败，观察文本即最终产物。
     */
    private record Prepared(int batchIndex, String callId, ChatEvent.ToolCallReady tc,
                            JsonNode args, String query, String failureObservation) {

        static Prepared ready(int batchIndex, Pending p, JsonNode args, String query) {
            return new Prepared(batchIndex, p.callId(), p.tc(), args, query, null);
        }

        AgentEvent.ToolStatus startedStatus() {
            return new AgentEvent.ToolStatus(tc.name(), "started", null, null, query, null);
        }

        static Prepared failed(Pending p, String failureObservation) {
            return new Prepared(-1, p.callId(), p.tc(), null, null, failureObservation);
        }
    }

    /** 单个工具执行结果：观察文本 + 该工具产生的待播报事件（串行/已直播的事件为空）。 */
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

    /** 工具生命周期事件出口：串行全直发；并行 finished 直发（完成先后）、附件/引用缓冲按序回放。 */
    private interface ToolEventSink {

        void started(AgentEvent.ToolStatus status);

        void finished(AgentEvent.ToolStatus status);

        void attachments(List<Attachment> items);

        void citations(List<Citation> refs);

        /** 直发出口返回空列表；缓冲出口返回记录的全部事件。 */
        List<AgentEvent> events();
    }

    /** 直发出口：事件即时推给客户端（串行路径）。 */
    private ToolEventSink directSink(String sid) {
        return new ToolEventSink() {
            @Override
            public void started(AgentEvent.ToolStatus status) {
                emit(sid, status);
            }

            @Override
            public void finished(AgentEvent.ToolStatus status) {
                emit(sid, status);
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

    /**
     * 并行出口：started 由编排方在阶段 2 开始时统一播报（此处跳过避免重复）；
     * finished 按完成先后即时播报；附件/引用缓冲，随阶段 3 按调用顺序回放。
     */
    private ToolEventSink bufferingSink(String sid) {
        return new ToolEventSink() {
            private final List<AgentEvent> buffered = new ArrayList<>();

            @Override
            public void started(AgentEvent.ToolStatus status) {
                // 阶段 2 开始时由编排方统一播报
            }

            @Override
            public void finished(AgentEvent.ToolStatus status) {
                emit(sid, status);
            }

            @Override
            public void attachments(List<Attachment> items) {
                buffered.add(new AgentEvent.AttachmentPushed(List.copyOf(items)));
            }

            @Override
            public void citations(List<Citation> refs) {
                buffered.add(new AgentEvent.CitationListed(List.copyOf(refs)));
            }

            @Override
            public List<AgentEvent> events() {
                return List.copyOf(buffered);
            }
        };
    }
}
