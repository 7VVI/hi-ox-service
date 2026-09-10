package com.hiox.agent.loop;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.agent.dto.Attachment;
import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.event.SequencedEvent;
import com.hiox.agent.finalize.PlaceholderResolver;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.pipeline.PreprocessPipeline;
import com.hiox.agent.pipeline.steps.NormalizeStep;
import com.hiox.agent.pipeline.steps.RuleRouteStep;
import com.hiox.agent.pipeline.steps.SlotCoreferenceRewriteStep;
import com.hiox.agent.rollout.FileRolloutStore;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.session.SlotMemory;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.SandboxedToolExecutor;
import com.hiox.agent.tool.Tool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 脚本化回合测试：不依赖任何外部服务，穷举核心回合路径，
 * 同时把 FileRolloutStore 拉进真实写入/回放链路。
 */
class TurnEngineScriptedTest {

    // ---------------- 假模型：按脚本逐轮回放（TOOL 步后自动期待下一轮文本） ----------------

    static final class Script implements ChatModelClient {

        sealed interface Step permits Text, ToolCall, TextTool {
        }
        record Text(String content) implements Step {
        }
        record ToolCall(String name, String argsJson) implements Step {
        }

        /** 解说词与工具调用同轮（真实模型常见形态）：解说词应被回滚，不进最终回答 */
        record TextTool(String narration, String name, String argsJson) implements Step {
        }

        private final List<Step> steps;
        private int cursor;

        Script(List<Step> steps) {
            this.steps = steps;
        }

        @Override
        public ModelDescriptor descriptor() {
            return ModelDescriptor.of("fake-model");
        }

        @Override
        public synchronized ChatCallHandle stream(ChatRequest r, Duration t, ChatStreamHandler h) {
            if (cursor >= steps.size()) {
                // 脚本耗尽：给一个安全兜底而不是悬挂
                h.onEvent(new ChatEvent.ContentDelta("(脚本外默认收尾)"));
                h.onEvent(new ChatEvent.Finish(FinishReason.STOP, new Usage(10, 3)));
                h.onComplete(descriptor(), new Usage(10, 3));
                return ChatCallHandle.noop();
            }
            Step s = steps.get(cursor++);
            if (s instanceof Text tx) {
                h.onEvent(new ChatEvent.ContentDelta(tx.content()));
                h.onEvent(new ChatEvent.Finish(FinishReason.STOP, new Usage(100, 20)));
                h.onComplete(descriptor(), new Usage(100, 20));
            } else if (s instanceof TextTool tt) {
                h.onEvent(new ChatEvent.ContentDelta(tt.narration()));
                h.onEvent(new ChatEvent.ToolCallReady(0, "call_test_t", tt.name(), tt.argsJson()));
                h.onEvent(new ChatEvent.Finish(FinishReason.TOOL_CALLS, new Usage(80, 5)));
                h.onComplete(descriptor(), new Usage(80, 5));
            } else {
                ToolCall tc = (ToolCall) s;
                h.onEvent(new ChatEvent.ToolCallReady(0, "call_test_1", tc.name(), tc.argsJson()));
                h.onEvent(new ChatEvent.Finish(FinishReason.TOOL_CALLS, new Usage(80, 5)));
                h.onComplete(descriptor(), new Usage(80, 5));
            }
            return ChatCallHandle.noop();
        }
    }

    // ---------------- 测试工具与占位符解析器 ----------------

    static class FakeProductTool implements AgentTool {

        @Override
        public ToolSpec.Policy policy() {
            return ToolSpec.Policy.parallel(2000, 8, 2000);
        }

        @Override
        public ToolSpec spec() {
            ObjectNode schema = JsonSchemaBuilder.object();
            JsonSchemaBuilder.property(schema, "sku", "string", "产品SKU");
            JsonSchemaBuilder.required(schema, "sku");
            // 只读目录查询：标记 parallelSafe，供同轮多工具并行编排
            return new ToolSpec("product_catalog", "查询测绘设备目录",
                    schema);
        }

        @Override
        public ToolResult execute(ToolContext ctx, com.fasterxml.jackson.databind.JsonNode args) {
            String sku = args.path("sku").asText("P102");
            ctx.session().slots().put(SlotMemory.LAST_PRODUCT_SKU, sku);
            return ToolResult.withAttachments("在目录中找到该产品(" + sku + ")。",
                    List.of(Attachment.productCard(sku, "航测无人机 HT-2000", "/img/ht2000.svg",
                            "https://shop.example.com/p/" + sku, Map.of("续航", "45min"))));
        }
    }

    @Capability(PlaceholderResolver.class)
    static class TestPlaceholderResolver implements PlaceholderResolver {

        @Override
        public String prefix() {
            return "产品";
        }

        @Override
        public Optional<Attachment> resolve(String id) {
            return "P102".equals(id)
                    ? Optional.of(Attachment.productCard(id, "航测无人机 HT-2000", "/img/ht2000.svg",
                    "https://shop.example.com/p/P102", Map.of()))
                    : Optional.empty();
        }
    }

    // ---------------- 组装 helper ----------------

    record Fixture(SessionState session, EventChannel channel,
                   List<SequencedEvent> received, SessionRepository repo) {
    }

    /** @param dsl 形如 List.of(TOOL(...), TEXT(...)) */
    static Fixture build(java.nio.file.Path rolloutDir, SessionRepository repo, List<Script.Step> steps,
                         boolean withProductTool, boolean withRollouts, PreprocessPipeline pipeline) {
        var received = new CopyOnWriteArrayList<SequencedEvent>();
        var channel = new EventChannel(withRollouts
                ? new FileRolloutStore(rolloutDir)
                : null);
        var state = repo.create("u1", "web");

        var tools = new ToolRegistry();
        if (withProductTool) {
            tools.register(new FakeProductTool());
        }
        var registry = new ExtensionRegistry();
        registry.register(new TestPlaceholderResolver());
        var engine = new TurnEngine(repo, channel, new Script(steps), tools,
                new SandboxedToolExecutor(tools), pipeline, registry, TurnEngine.Policies.defaults());

        var holder = new Object() {
            TurnEngine e;
        };
        holder.e = engine;
        channel.subscribe(state.id(), received::add);
        FIXTURES.add(new Running(state.id(), engine));
        return new Fixture(state, channel, received, repo);
    }

    private static final List<Running> FIXTURES = new CopyOnWriteArrayList<>();

    private record Running(String sessionId, TurnEngine engine) {
    }

    static List<String> types(List<SequencedEvent> evs) {
        return evs.stream().map(e -> e.payload().getClass().getSimpleName()).toList();
    }

    static Script.Text text(String s) {
        return new Script.Text(s);
    }

    static Script.ToolCall tool(String name, String argsJson) {
        return new Script.ToolCall(name, argsJson);
    }

    static Script.TextTool textTool(String narration, String name, String argsJson) {
        return new Script.TextTool(narration, name, argsJson);
    }

    // ------------------------------ 用例 ------------------------------

    @TempDir
    Path tmp;

    @Test
    void toolRoundThenTextAnswer_producesFullProtocolSequence_andReplayableRollout() {
        var repo = new SessionRepository.InMemory();
        Path rollDir = tmp.resolve("rollouts-1");
        Fixture fx = build(rollDir, repo, List.of(
                tool("product_catalog", "{\"sku\":\"P102\"}"),
                text("HT-2000 续航约45分钟，详见【产品:P102】。")),
                true, true,
                new PreprocessPipeline(List.of(
                        new NormalizeStep(), new SlotCoreferenceRewriteStep(), new RuleRouteStep())));

        TurnEngine engine = currentEngine(fx);
        engine.handle(fx.session().id(), UserInput.text("HT-2000 能飞多久？", "m-1"));

        List<String> names = types(fx.received());
        assertEquals("TurnCompleted", names.get(names.size() - 1), "终态必须是 completed");
        assertTrue(names.contains("AttachmentPushed"), "工具与占位符都应产生附件: " + names);
        assertTrue(names.contains("ToolStatus"));
        assertTrue(names.contains("UsageReported"));

        assertEquals("P102", fx.session().slots().get(SlotMemory.LAST_PRODUCT_SKU).orElse(""));
        assertEquals(1, fx.session().history().size());

        long eventsSeen = fx.received().size();
        var replay = new FileRolloutStore(rollDir).replayAfter(fx.session().id(), 0);
        assertEquals(eventsSeen, replay.size(), "rollout 应完整记录全部事件");
        long prev = 0;
        for (var e : replay) {
            assertTrue(e.seq() > prev, "seq 必须单调递增");
            prev = e.seq();
        }
    }

    @Test
    void modelDrivenClarify_persistsPending_thenOptionSelectionConsumesIt() {
        var repo = new SessionRepository.InMemory();
        Fixture fx = build(tmp.resolve("r2"), repo, List.of(
                tool("ask_clarify", "{\"question\":\"您咨询哪类设备？\",\"options\":"
                        + "[{\"id\":\"1\",\"label\":\"RTK接收机\"},{\"id\":\"2\",\"label\":\"全站仪\"}]}")),
                false, false,
                new PreprocessPipeline(List.of(new NormalizeStep())));

        currentEngine(fx).handle(fx.session().id(), UserInput.text("怎么安装", "m-1"));

        assertTrue(types(fx.received()).contains("ClarifyRequested"));
        assertNotNull(fx.session().pendingClarify(), "澄清应挂起");
        var finished = fx.received().get(fx.received().size() - 1).payload();
        assertTrue(finished instanceof AgentEvent.TurnCompleted t && "clarify".equals(t.finishReason()));

        // —— 用户点选"全站仪" → 新一轮作答，槽位被更新
        Script resume = new Script(List.of(text("TS 全站仪的安装步骤如下…")));
        var emptyTools = new ToolRegistry();
        var engine2 = new TurnEngine(fx.repo(), fx.channel(), resume, emptyTools,
                new SandboxedToolExecutor(emptyTools),
                new PreprocessPipeline(List.of(new NormalizeStep())),
                new ExtensionRegistry(), TurnEngine.Policies.defaults());
        int before = fx.received().size();
        engine2.handle(fx.session().id(), UserInput.clarifyAnswer("2", null, "m-2"));

        assertTrue(fx.received().size() > before);
        var last = fx.received().get(fx.received().size() - 1).payload();
        assertTrue(last instanceof AgentEvent.TurnCompleted t && "stop".equals(t.finishReason()),
                "选项应被消费并进入正常作答: " + last);
        assertTrue(fx.session().slots().get(SlotMemory.PENDING_TOPIC).orElse("").contains("全站仪"),
                "选中项应写入主题槽位");
        assertFalse(fx.session().pendingClarify() != null && !fx.session().history().isEmpty()
                        && fx.session().pendingClarify() != null,
                "pendingClarify 应已被清空（若未清空后续轮会误消费）");
    }

    @Test
    void toolRoundNarration_neverStreamed_clientReceivesFinalReplyOnly() {
        var repo = new SessionRepository.InMemory();
        String narration = "我先帮您检索一下相关信息。";
        Fixture fx = build(tmp.resolve("r4"), repo, List.of(
                textTool(narration, "product_catalog", "{\"sku\":\"P102\"}"),
                text("HT-2000 续航约45分钟。")),
                true, false,
                new PreprocessPipeline(List.of(new NormalizeStep())));

        currentEngine(fx).handle(fx.session().id(), UserInput.text("HT-2000 能飞多久？", "m-1"));

        // 工具轮解说词从头到尾不外发：所有 DeltaText 拼起来 == 最后一轮纯文本
        String streamed = fx.received().stream()
                .map(SequencedEvent::payload)
                .filter(p -> p instanceof AgentEvent.DeltaText)
                .map(p -> ((AgentEvent.DeltaText) p).text())
                .reduce("", String::concat);
        assertFalse(streamed.contains(narration), "解说词不应推送: " + streamed);
        assertEquals("HT-2000 续航约45分钟。", streamed);

        // 工具状态与附件照常推送（ReAct 协议面完整）
        assertTrue(types(fx.received()).contains("ToolStatus"));
        assertTrue(types(fx.received()).contains("AttachmentPushed"));
        assertEquals(1, fx.session().history().size());
    }

    @Test
    void ruleRouter_sendsHumanKeywordsWithoutTouchingModel() {
        var repo = new SessionRepository.InMemory();
        Fixture fx = build(tmp.resolve("r3"), repo,
                List.of(text("不应被调用")), false, false,
                new PreprocessPipeline(List.of(new NormalizeStep(), new RuleRouteStep())));

        currentEngine(fx).handle(fx.session().id(),
                UserInput.text("我要投诉你们的服务，转人工！", "m-9"));

        List<String> names = types(fx.received());
        assertTrue(names.contains("DeltaText"));
        assertFalse(names.contains("ToolStatus"), "不应触发模型工具轮");
        var finished = fx.received().get(fx.received().size() - 1).payload();
        assertTrue(finished instanceof AgentEvent.TurnCompleted t
                && "human_handoff".equals(t.finishReason()));

        // 一期无人工坐席：话术不承诺"已转接"，而是给出服务热线
        String streamed = fx.received().stream()
                .map(SequencedEvent::payload)
                .filter(p -> p instanceof AgentEvent.DeltaText)
                .map(p -> ((AgentEvent.DeltaText) p).text())
                .reduce("", String::concat);
        assertTrue(streamed.contains("服务热线"), "应引导拨打服务热线: " + streamed);
        assertFalse(streamed.contains("正在为您转接"), "不得谎称已转接人工");
    }

    /** 取当前 fixture 的引擎（多个用例共享静态结构时的直取方式）。 */
    private static TurnEngine currentEngine(Fixture fx) {
        return FIXTURES.stream()
                .filter(r -> r.sessionId().equals(fx.session().id()))
                .reduce((a, b) -> b)
                .map(Running::engine)
                .orElseThrow();
    }
}
