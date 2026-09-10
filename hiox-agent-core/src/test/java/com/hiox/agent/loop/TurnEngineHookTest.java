package com.hiox.agent.loop;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.event.SequencedEvent;
import com.hiox.agent.hook.ToolHook;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.pipeline.PreprocessPipeline;
import com.hiox.agent.pipeline.steps.NormalizeStep;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.session.SlotMemory;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.SandboxedToolExecutor;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具 Hook 集成：前置拦截（跳过沙箱、观察文本回灌模型）、
 * 参数改写（沙箱按改写后参数执行）、后置观察文本变换。
 */
class TurnEngineHookTest {

    // ---------------- 记录请求的脚本模型 ----------------

    static final class RecordingScript implements ChatModelClient {

        sealed interface Step permits ToolCallStep, ParallelCalls, TextStep {
        }

        record ToolCallStep(String name, String argsJson) implements Step {
        }

        /** 同一轮模型返回的多个工具调用（触发引擎并行编排）。 */
        record ParallelCalls(List<ToolCallStep> calls) implements Step {

            ParallelCalls(ToolCallStep... calls) {
                this(List.of(calls));
            }
        }

        record TextStep(String content) implements Step {
        }

        private final List<Step> steps;
        private int cursor;
        final List<ChatRequest> requests = new ArrayList<>();

        RecordingScript(List<Step> steps) {
            this.steps = steps;
        }

        @Override
        public ModelDescriptor descriptor() {
            return ModelDescriptor.of("fake-model");
        }

        @Override
        public synchronized ChatCallHandle stream(ChatRequest r, Duration t, ChatStreamHandler h) {
            requests.add(r);
            if (cursor >= steps.size()) {
                h.onEvent(new ChatEvent.ContentDelta("(兜底收尾)"));
                h.onEvent(new ChatEvent.Finish(FinishReason.STOP, new Usage(10, 3)));
                h.onComplete(descriptor(), new Usage(10, 3));
                return ChatCallHandle.noop();
            }
            Step s = steps.get(cursor++);
            if (s instanceof TextStep tx) {
                h.onEvent(new ChatEvent.ContentDelta(tx.content()));
                h.onEvent(new ChatEvent.Finish(FinishReason.STOP, new Usage(100, 20)));
                h.onComplete(descriptor(), new Usage(100, 20));
            } else if (s instanceof ParallelCalls pc) {
                int i = 0;
                for (ToolCallStep tc : pc.calls()) {
                    h.onEvent(new ChatEvent.ToolCallReady(i, "call_h" + i, tc.name(), tc.argsJson()));
                    i++;
                }
                h.onEvent(new ChatEvent.Finish(FinishReason.TOOL_CALLS, new Usage(80, 5)));
                h.onComplete(descriptor(), new Usage(80, 5));
            } else {
                ToolCallStep tc = (ToolCallStep) s;
                h.onEvent(new ChatEvent.ToolCallReady(0, "call_h1", tc.name(), tc.argsJson()));
                h.onEvent(new ChatEvent.Finish(FinishReason.TOOL_CALLS, new Usage(80, 5)));
                h.onComplete(descriptor(), new Usage(80, 5));
            }
            return ChatCallHandle.noop();
        }
    }

    // ---------------- 测试 Hook ----------------

    /** 前置拦截：命中"激光"关键字的目录查询直接拒绝。 */
    @Capability(ToolHook.class)
    static class DenyLaserHook implements ToolHook {

        @Override
        public String name() {
            return "deny-laser";
        }

        @Override
        public boolean matches(String toolName) {
            return "product_catalog".equals(toolName);
        }

        @Override
        public Before beforeTool(ToolCall call) {
            return call.argsJson() != null && call.argsJson().contains("激光")
                    ? Before.deny("[hook] 激光类目录查询已按合规策略拦截。")
                    : Before.proceed();
        }
    }

    /** 参数改写：无论模型给什么参数，一律按 P102 查询。 */
    @Capability(ToolHook.class)
    static class RewriteSkuHook implements ToolHook {

        @Override
        public String name() {
            return "rewrite-sku";
        }

        @Override
        public Before beforeTool(ToolCall call) {
            return Before.proceedWithArgs("{\"sku\":\"P102\"}");
        }
    }

    /** 后置变换：给观察文本追加提示。 */
    @Capability(ToolHook.class)
    static class AppendNoteHook implements ToolHook {

        @Override
        public String name() {
            return "append-note";
        }

        @Override
        public String afterTool(ToolCall call, String observation) {
            return observation + "\n[hint] 以官方资料为准。";
        }
    }

    // ---------------- 用例 ----------------

    @TempDir
    Path tmp;

    /** 组装引擎并把收到的全部事件收进列表。 */
    private record Fixture(SessionState session, List<SequencedEvent> received) {
    }

    private Fixture run(RecordingScript script, List<ToolHook> hooks) {
        var received = new CopyOnWriteArrayList<SequencedEvent>();
        var channel = new EventChannel(null);
        var repo = new SessionRepository.InMemory();
        var state = repo.create("u1", "web");

        var tools = new ToolRegistry();
        tools.register(new TurnEngineScriptedTest.FakeProductTool());
        var registry = new ExtensionRegistry();
        hooks.forEach(registry::register);

        var engine = new TurnEngine(repo, channel, script, tools,
                new SandboxedToolExecutor(tools),
                new PreprocessPipeline(List.of(new NormalizeStep())),
                registry, TurnEngine.Policies.defaults());
        channel.subscribe(state.id(), received::add);
        engine.handle(state.id(), UserInput.text("查一下这款产品", "m-1"));
        return new Fixture(state, received);
    }

    /** 第二轮请求里 role=tool 的观察文本（模型实际看到的内容）。 */
    private static String toolObservationSeenByModel(RecordingScript script) {
        return script.requests.get(script.requests.size() - 1).messages().stream()
                .filter(m -> m.role() == AgentMessage.Role.TOOL)
                .map(AgentMessage::safeText)
                .reduce("", (a, b) -> a + b);
    }

    @Test
    void denyHook_skipsSandbox_andFeedsDenialTextToModel() {
        var script = new RecordingScript(List.of(
                new RecordingScript.ToolCallStep("product_catalog", "{\"sku\":\"激光雷达\"}"),
                new RecordingScript.TextStep("已按合规策略向您说明。")));
        Fixture fx = run(script, List.of(new DenyLaserHook()));

        // 沙箱被跳过：无工具生命周期事件、无附件、槽位未被写入
        List<String> names = fx.received().stream()
                .map(e -> e.payload().getClass().getSimpleName()).toList();
        assertFalse(names.contains("ToolStatus"), "拦截后不应产生工具事件: " + names);
        assertFalse(names.contains("AttachmentPushed"));
        assertEquals("", fx.session().slots().get(SlotMemory.LAST_PRODUCT_SKU).orElse(""));

        // 拦截说明文本作为观察结果回灌给了模型
        String obs = toolObservationSeenByModel(script);
        assertTrue(obs.contains("激光类目录查询已按合规策略拦截"), obs);
    }

    @Test
    void rewriteHook_executesWithRewrittenArgs_andAfterHookTransformsObservation() {
        var script = new RecordingScript(List.of(
                new RecordingScript.ToolCallStep("product_catalog", "{\"sku\":\"WRONG\"}"),
                new RecordingScript.TextStep("好的。")));
        Fixture fx = run(script, List.of(new RewriteSkuHook(), new AppendNoteHook()));

        // 沙箱按改写后的参数执行（槽位落的是 P102）
        assertEquals("P102", fx.session().slots().get(SlotMemory.LAST_PRODUCT_SKU).orElse(""));

        // 后置 Hook 的追加提示出现在模型看到的观察文本里
        String obs = toolObservationSeenByModel(script);
        assertTrue(obs.contains("[hint] 以官方资料为准。"), obs);
    }

    @Test
    void noHooks_behavesAsBefore() {
        var script = new RecordingScript(List.of(
                new RecordingScript.ToolCallStep("product_catalog", "{\"sku\":\"P102\"}"),
                new RecordingScript.TextStep("好的。")));
        Fixture fx = run(script, List.of());

        List<String> names = fx.received().stream()
                .map(e -> e.payload().getClass().getSimpleName()).toList();
        assertTrue(names.contains("ToolStatus"));
        assertTrue(names.contains("AttachmentPushed"));
        String obs = toolObservationSeenByModel(script);
        assertFalse(obs.contains("[hint]"), "无 Hook 时观察文本保持原样");
    }

    // ---------------- 并行编排 ----------------

    /** 并行安全的阻塞工具：两个调用必须同时在跑才能通过栅栏，否则视为串行。 */
    @Capability(com.hiox.agent.tool.Tool.class)
    static final class BarrierPairTool implements AgentTool {

        private final java.util.concurrent.CountDownLatch bothRunning = new java.util.concurrent.CountDownLatch(2);
        private volatile boolean concurrent = true;

        @Override
        public ToolSpec.Policy policy() {
            return ToolSpec.Policy.parallel(8000, 8, 2000);
        }

        @Override
        public ToolSpec spec() {
            var schema = com.hiox.agent.tool.JsonSchemaBuilder.object();
            com.hiox.agent.tool.JsonSchemaBuilder.property(schema, "q", "string", "查询词");
            return new ToolSpec("slow_query", "慢查询", schema);
        }

        @Override
        public ToolResult execute(ToolContext ctx, JsonNode args) {
            bothRunning.countDown();
            try {
                // 串行执行时第一个调用必然等不到第二个 → 超时并标记非并发
                if (!bothRunning.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    concurrent = false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                concurrent = false;
            }
            return ToolResult.text("done-" + args.path("q").asText(""));
        }
    }

    @Test
    void parallelSafeBatch_runsConcurrently_withDeterministicEventOrder() {
        var barrierTool = new BarrierPairTool();
        var received = new CopyOnWriteArrayList<SequencedEvent>();
        var channel = new EventChannel(null);
        var repo = new SessionRepository.InMemory();
        var state = repo.create("u1", "web");

        var tools = new ToolRegistry();
        tools.register(barrierTool);
        var registry = new ExtensionRegistry();

        var script = new RecordingScript(List.of(
                new RecordingScript.ParallelCalls(
                        new RecordingScript.ToolCallStep("slow_query", "{\"q\":\"A\"}"),
                        new RecordingScript.ToolCallStep("slow_query", "{\"q\":\"B\"}")),
                new RecordingScript.TextStep("两路查询完成。")));

        var engine = new TurnEngine(repo, channel, script, tools,
                new SandboxedToolExecutor(tools),
                new PreprocessPipeline(List.of(new NormalizeStep())),
                registry, TurnEngine.Policies.defaults());
        channel.subscribe(state.id(), received::add);
        engine.handle(state.id(), UserInput.text("并行查一下", "m-1"));

        // 并发证明：两个调用同时运行（串行时第一个 await 必然超时）
        assertTrue(barrierTool.concurrent, "parallelSafe 批次应并发执行");

        // 事件顺序：started×2 统一前置，finished×2 按调用顺序回放
        List<String> toolEvents = received.stream()
                .map(SequencedEvent::payload)
                .filter(p -> p instanceof AgentEvent.ToolStatus s && "slow_query".equals(s.tool()))
                .map(p -> ((AgentEvent.ToolStatus) p).state())
                .toList();
        assertEquals(List.of("started", "started", "finished", "finished"), toolEvents,
                "并行批次的 started 统一前置，finished 按调用顺序回放");

        // 观察文本与各自参数严格配对（模型第二轮看到的 tool 消息）
        List<String> toolMsgs = script.requests.get(script.requests.size() - 1).messages().stream()
                .filter(m -> m.role() == AgentMessage.Role.TOOL)
                .map(AgentMessage::safeText).toList();
        assertEquals(List.of("done-A", "done-B"), toolMsgs);

        // 脚本收尾文本正常外发
        var streamed = received.stream()
                .map(SequencedEvent::payload)
                .filter(p -> p instanceof AgentEvent.DeltaText)
                .map(p -> ((AgentEvent.DeltaText) p).text())
                .reduce("", String::concat);
        assertTrue(streamed.contains("两路查询完成。"));
    }
}