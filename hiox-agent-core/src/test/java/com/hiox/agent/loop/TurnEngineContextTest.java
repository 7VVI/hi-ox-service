package com.hiox.agent.loop;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.context.CompactedContext;
import com.hiox.agent.context.ContextAssembler;
import com.hiox.agent.context.ContextCompactor;
import com.hiox.agent.context.ContextCompactors;
import com.hiox.agent.context.ContextFrame;
import com.hiox.agent.context.ContextTokenCounter;
import com.hiox.agent.context.archive.FileContextArchive;
import com.hiox.agent.context.ContextManager;
import com.hiox.agent.context.ContextPolicy;
import com.hiox.agent.context.ContextSummarizer;
import com.hiox.agent.context.SystemPromptAssembler;
import com.hiox.agent.context.TokenEstimator;
import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.event.SequencedEvent;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.pipeline.PreprocessPipeline;
import com.hiox.agent.session.FileSessionRepository;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.skill.SkillRegistry;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.SandboxedToolExecutor;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.agent.trace.SpanSink;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import com.hiox.model.provider.ProviderFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 真实引擎/上下文管理器 + 同步模型脚本；不使用 LLM、数据库或网络。 */
@Timeout(30)
class TurnEngineContextTest {
    private static final String QUERY = "当前问题唯一标记：请核对测量结果";
    private static final String TOOL_NAME = "context_test_tool";
    private static final ModelDescriptor MODEL = ModelDescriptor.of("context-script");
    private static final Usage USAGE = new Usage(1, 1);

    @TempDir
    Path tmp;

    @Test
    void everyModelCallIncludingToolFollowupsIsBudgeted() {
        var policy = policy(12_000, 3);
        var observed = new ArrayList<ContextFrame>();
        var compactors = new ArrayList<ContextCompactor>();
        compactors.add(new ContextCompactor() {
            public String name() { return "observe-budget-pressure"; }
            public ContextFrame compact(ContextFrame frame, Support support) {
                observed.add(frame);
                return frame;
            }
        });
        compactors.addAll(ContextCompactors.defaults());
        // 不让外置结果先截短数据，确保后续两轮确实需要经过请求预算关口。
        var tool = new CountingTool("工具成功结果：" + "测".repeat(20_000));
        int modelWindow = 8_000 + policy.outputTokens() + policy.safetyTokens();
        var model = new Script(modelWindow, List.of(tool("call-1"), tool("call-2"), text("已核对")));
        var fx = fixture(model, manager(policy, compactors), tool);
        seedHistory(fx, 700);

        fx.handle(QUERY);

        assertEquals(3, model.requests.size(), "初始请求和两次工具后续请求都应到达模型");
        assertEquals(2, tool.executions.get());
        assertEquals(3, observed.size(), "每次新增大工具结果都应重新触发预算治理");
        assertTrue(observed.getFirst().exchanges().isEmpty());
        assertTrue(observed.get(1).exchanges().stream().anyMatch(m -> m.role() == AgentMessage.Role.TOOL));
        for (var request : model.requests) {
            assertBudgeted(request, policy, modelWindow);
            assertProtected(request, QUERY);
            assertToolPairs(request);
        }
        assertTrue(model.requests.get(1).messages().stream()
                .anyMatch(m -> "call-1".equals(m.toolCallId())));
        assertTrue(model.requests.get(2).messages().stream()
                .anyMatch(m -> "call-2".equals(m.toolCallId())));
        assertSuccessful(fx);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void overflowBeforeOutputRetriesWithStrictlySmallerRequest(boolean throwFromStream) {
        var manager = ContextManager.defaults(40_000);
        Step overflow = h -> {
            if (throwFromStream) throw overflow();
            h.onError(overflow());
        };
        var model = new Script(100_000, List.of(overflow, text("恢复成功")));
        var fx = fixture(model, manager);
        seedHistory(fx, 900);

        fx.handle(QUERY);

        assertEquals(2, model.requests.size());
        assertShrunk(model.requests.getFirst(), model.requests.getLast(), manager.policy());
        for (var request : model.requests) {
            assertProtected(request, QUERY);
            assertBudgeted(request, manager.policy(), model.contextWindow());
        }
        assertEquals("恢复成功", fx.state().history().getLast().assistantDigest());
        assertSuccessful(fx);
    }

    @Test
    void overflowAfterSuccessfulToolRetriesOnlyModelNotTool() {
        var manager = ContextManager.defaults(40_000);
        var tool = new CountingTool("执行成功凭据 UNIQUE-RECEIPT-42");
        var model = new Script(100_000, List.of(tool("committed-call"),
                h -> h.onError(overflow()), text("已经完成")));
        var fx = fixture(model, manager, tool);
        seedHistory(fx, 900);

        fx.handle(QUERY);

        assertEquals(3, model.requests.size());
        assertEquals(1, tool.executions.get(), "恢复只能重发模型请求，不能重跑已成功工具");
        assertShrunk(model.requests.get(1), model.requests.get(2), manager.policy());
        for (var request : model.requests.subList(1, 3)) {
            assertProtected(request, QUERY);
            assertToolPairs(request);
            assertEquals(1, request.messages().stream()
                    .filter(m -> "committed-call".equals(m.toolCallId())).count());
            assertTrue(request.messages().stream().anyMatch(m -> m.safeText().contains("UNIQUE-RECEIPT-42")),
                    "重试请求必须保留工具已成功的事实");
        }
        assertSuccessful(fx);
    }

    enum OutputKind { CONTENT, REASONING, TOOL_CALL }

    @ParameterizedTest
    @EnumSource(OutputKind.class)
    void overflowAfterAnyOutputDoesNotRetry(OutputKind outputKind) {
        var manager = ContextManager.defaults(40_000);
        var tool = new CountingTool("不应执行");
        Step partial = h -> {
            h.onEvent(switch (outputKind) {
                case CONTENT -> new ChatEvent.ContentDelta("已经生成的部分");
                // 不含句末符，覆盖引擎尚未冲刷 reasoning 缓冲的情况。
                case REASONING -> new ChatEvent.ReasoningDelta("正在核对");
                case TOOL_CALL -> new ChatEvent.ToolCallReady(0, "uncommitted-call", TOOL_NAME, "{}");
            });
            h.onError(overflow());
        };
        var model = new Script(100_000, List.of(partial, text("不应重试")));
        var fx = fixture(model, manager, tool);
        // 保留充足可压缩历史，避免“无法缩小”掩盖错误的重试判断。
        seedHistory(fx, 900);

        fx.handle(QUERY);

        assertEquals(1, model.requests.size(), "已有 " + outputKind + " 产出，不允许重试");
        assertEquals(0, tool.executions.get(), "失败模型轮里的 tool_call 不应执行");
        assertContextDegraded(fx);
        if (outputKind == OutputKind.CONTENT) {
            assertTrue(events(fx, AgentEvent.DeltaText.class).stream()
                    .anyMatch(e -> e.text().contains("已经生成的部分")));
        } else if (outputKind == OutputKind.REASONING) {
            assertEquals("正在核对", events(fx, AgentEvent.ReasoningDelta.class).getFirst().text());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3})
    void repeatedOverflowHonorsRecoveryLimitCompletesOnceAndReleasesSession(int maxRecoveryAttempts) {
        var policy = policy(160_000, maxRecoveryAttempts);
        // 每次仅按目标预算移除必要的完整旧轮次，让各次恢复都有可压缩空间。
        var manager = manager(policy, List.of(new BudgetedHistory()));
        // 恢复次数取决于预算可缩空间，故用开关步骤：第一回合恒超限，放开后下一回合正常应答。
        var released = new java.util.concurrent.atomic.AtomicBoolean();
        Step overflowThenRelease = h -> {
            if (released.get()) {
                h.onEvent(new ChatEvent.ContentDelta("下一回合成功"));
                h.onEvent(new ChatEvent.Finish(FinishReason.STOP, USAGE));
                h.onComplete(MODEL, USAGE);
            } else {
                h.onError(overflow());
            }
        };
        var model = new Script(200_000, java.util.Collections.nCopies(12, overflowThenRelease));
        var fx = fixture(model, manager);
        seedHistory(fx, 5_000);

        fx.handle(QUERY);

        assertTrue(model.requests.size() >= 1 && model.requests.size() <= policy.maxRecoveryAttempts() + 1,
                "恢复次数必须落在 [0, maxRecoveryAttempts] 内；预算无法再缩小时应本地终止而不是空转重试");
        for (int i = 0; i < model.requests.size(); i++) {
            assertProtected(model.requests.get(i), QUERY);
            assertBudgeted(model.requests.get(i), policy, model.contextWindow());
            if (i > 0) assertShrunk(model.requests.get(i - 1), model.requests.get(i), policy);
        }
        assertContextDegraded(fx);

        fx.received.clear();
        int afterDegrade = model.requests.size();
        released.set(true);
        fx.handle("下一回合的新问题");
        assertEquals(afterDegrade + 1, model.requests.size(), "超限降级不能把会话锁死，下一回合必须正常调用一次");
        assertSuccessful(fx);
    }

    @Test
    void uncompressibleCurrentUserStopsLocallyWithoutCallingModel() {
        var policy = policy(8_000, 3);
        var model = new Script(30_000, List.of(text("不应调用")));
        var fx = fixture(model, manager(policy, ContextCompactors.defaults()));
        String oversizedUser = "本次用户输入必须完整保留：" + "测".repeat(30_000);

        fx.handle(oversizedUser);

        assertTrue(model.requests.isEmpty(), "系统指令和当前问题本身超预算，应在本地终止");
        assertTrue(fx.state().history().isEmpty(), "本地拒绝不应保存虚构模型回答");
        assertContextDegraded(fx);
    }

    @Test
    void twelfthTurnCheckpointsSixOldTurnsAndNewQueryNeverEntersOldMemory() {
        Path dir = tmp.resolve("rolling-sessions");
        Path archiveDir = tmp.resolve("rolling-archive");
        var repo = new FileSessionRepository(dir);
        var model = new Script(200_000, answers(1, 13));
        var manager = persistentManager(archiveDir);
        var fx = fixture(repo, repo.create("user", "test"), model, manager);
        for (int turn = 1; turn <= 13; turn++) {
            fx.received.clear();
            fx.handle(question(turn));
            assertSuccessful(fx);
            if (turn == 11) assertTrue(fx.state().rollingSummary().isBlank());
            if (turn == 12) {
                assertEquals(6, fx.state().history().size());
                assertEquals(1, manager.memory().archive().latest(fx.sessionId).orElseThrow().version());
            }
        }

        assertEquals(13, model.requests.size());
        assertEquals(7, fx.state().history().size(), "批次压缩后新轮次累积，不能每轮重新摘要");
        String summary = fx.state().rollingSummary();
        assertFalse(summary.isBlank(), "第 12 轮应把前 6 轮写入结构化记忆");
        assertEquals(summary, CompactedContext.parse(summary).toXml());
        assertTrue(summary.length() <= 6000);
        for (int turn = 1; turn <= 6; turn++) {
            assertTrue(summary.contains(question(turn)));
            assertTrue(summary.contains(answer(turn)));
        }
        assertFalse(summary.contains(question(7)), "热区不能提前混进 checkpoint");
        assertFalse(summary.contains(question(13)), "当前问题不属于淘汰历史");
        assertFalse(summary.contains(answer(13)));
        assertEquals(question(7), fx.state().history().getFirst().userPreview());
        assertEquals(1, manager.memory().archive().latest(fx.sessionId).orElseThrow().version());

        var restartedRepo = new FileSessionRepository(dir);
        var restored = restartedRepo.find(fx.sessionId).orElseThrow();
        assertTrue(restored.history().isEmpty(), "会话快照只存元数据，原文事实源是归档");
        assertEquals(summary, persistentManager(archiveDir).memory().archive()
                .latest(fx.sessionId).orElseThrow().summary(), "摘要只存在于归档检查点");
        var resumedModel = new Script(200_000, List.of(text(answer(14))));
        var resumed = fixture(restartedRepo, restored, resumedModel, persistentManager(archiveDir));
        resumed.handle(question(14));

        assertEquals(1, resumedModel.requests.size());
        var request = resumedModel.requests.getFirst();
        assertProtected(request, question(14));
        String memory = memoryText(request);
        assertTrue(memory.contains(question(1)), "重启后模型应看到第一轮的摘要记忆");
        assertTrue(memory.contains(answer(1)));
        assertFalse(memory.contains(question(14)), "新问题只应作为本轮用户消息，不能提前进入旧摘要");
        assertEquals(1, request.messages().stream().filter(m -> m.safeText().contains(question(14))).count());
        assertFalse(resumed.state().rollingSummary().contains(question(14)));
        assertFalse(resumed.state().rollingSummary().contains(answer(14)));
        assertSuccessful(resumed);
        assertEquals(summary, persistentManager(archiveDir).memory().archive()
                .latest(fx.sessionId).orElseThrow().summary(),
                "新问题不得写入旧摘要，检查点保持不变");
        assertEquals(new FileSessionRepository(dir).find(fx.sessionId).orElseThrow().history().size(), 0);
    }

    @Test
    void regenerationDoesNotKeepReplacedAnswerInRequestsOrLaterPersistedSummary() {
        Path dir = tmp.resolve("regenerated-sessions");
        Path archiveDir = tmp.resolve("regenerated-archive");
        String replacedAnswer = "已确认 REPLACED-ANSWER-DO-NOT-REMEMBER";
        String replacement = "已确认 CORRECT-REGENERATED-ANSWER";
        var originalSteps = new ArrayList<>(answers(1, 12));
        originalSteps.add(text(replacedAnswer));
        var repo = new FileSessionRepository(dir);
        var model = new Script(200_000, originalSteps);
        var fx = fixture(repo, repo.create("user", "test"), model, persistentManager(archiveDir));
        for (int turn = 1; turn <= 13; turn++) fx.handle(question(turn));
        assertEquals(13, model.requests.size());
        assertTrue(fx.state().rollingSummary().contains(answer(1)));
        assertEquals(replacedAnswer, fx.state().history().getLast().assistantDigest());

        var restartedRepo = new FileSessionRepository(dir);
        var regeneratedSteps = new ArrayList<Step>();
        regeneratedSteps.add(text(replacement));
        regeneratedSteps.addAll(answers(14, 25));
        var regeneratedModel = new Script(200_000, regeneratedSteps);
        var regeneratedManager = persistentManager(archiveDir);
        var regenerated = fixture(restartedRepo, restartedRepo.find(fx.sessionId).orElseThrow(),
                regeneratedModel, regeneratedManager);
        regenerated.engine.handle(fx.sessionId, UserInput.regenerated(question(13), "regenerate-13"));
        assertTrue(regeneratedManager.memory().archive().read(fx.sessionId, -1, 50).stream()
                .noneMatch(t -> t.assistant().contains(replacedAnswer)), "旧回答必须从 active raw 中退出");

        assertEquals(1, regeneratedModel.requests.size());
        assertProtected(regeneratedModel.requests.getFirst(), question(13));
        assertFalse(allText(regeneratedModel.requests.getFirst()).contains(replacedAnswer));
        assertEquals(replacement, regenerated.state().history().getLast().assistantDigest());
        assertFalse(regenerated.state().rollingSummary().contains(replacedAnswer));
        assertSuccessful(regenerated);

        // 再推进 12 轮，让重新生成的回答也进入淘汰摘要，检测延迟出现的旧回答污染。
        for (int turn = 14; turn <= 25; turn++) {
            regenerated.received.clear();
            regenerated.handle(question(turn));
            assertSuccessful(regenerated);
        }
        assertEquals(13, regeneratedModel.requests.size());
        for (var request : regeneratedModel.requests) {
            assertFalse(allText(request).contains(replacedAnswer));
        }
        var finalRepo = new FileSessionRepository(dir);
        var finalState = finalRepo.find(fx.sessionId).orElseThrow();
        var finalArchive = persistentManager(archiveDir).memory().archive();
        assertTrue(finalArchive.latest(fx.sessionId).orElseThrow().summary().contains(replacement),
                "被淘汰的应是新回答而非旧回答");
        assertFalse(finalArchive.latest(fx.sessionId).orElseThrow().summary().contains(replacedAnswer));
        assertTrue(finalArchive.read(fx.sessionId, -1, 50).stream()
                .noneMatch(t -> t.assistant().contains(replacedAnswer)), "active 原文不含被替换回答");
        var finalModel = new Script(200_000, List.of(text(answer(26))));
        var finalFx = fixture(finalRepo, finalState, finalModel, persistentManager(archiveDir));
        finalFx.handle(question(26));
        assertEquals(1, finalModel.requests.size());
        assertTrue(memoryText(finalModel.requests.getFirst()).contains(replacement));
        assertFalse(allText(finalModel.requests.getFirst()).contains(replacedAnswer));
        assertSuccessful(finalFx);
    }

    @Test
    void longOriginalMessagesPersistWithoutExpiringToolReferences() {
        Path archiveDir = tmp.resolve("original-messages-archive");
        var repo = new FileSessionRepository(tmp.resolve("original-messages"));
        String query = "ORIGINAL-QUESTION" + "测".repeat(14_000);
        String answer = "ORIGINAL-ANSWER" + "量".repeat(14_000);
        var model = new Script(100_000, List.of(text(answer)));
        var manager = persistentManager(archiveDir);
        var fx = fixture(repo, repo.create("user", "test"), model, manager);
        fx.handle(query);
        assertSuccessful(fx);
        // 原文只追加进归档：重启后从归档重建，长度与内容不变（不会被预览/摘要截断）。
        var restored = new com.hiox.agent.session.SessionState(fx.sessionId, "user", "test");
        persistentManager(archiveDir).memory().restore(restored, 10_000);
        assertEquals(query, restored.history().getLast().userPreview());
        assertEquals(answer, restored.history().getLast().assistantDigest());
    }

    private static ContextPolicy policy(int budget, int recoveryAttempts) {
        return new ContextPolicy(budget, 512, 256, 0.8, 3,
                100_000, 256, 512, recoveryAttempts, Duration.ofMillis(500), 2_048);
    }

    /** 文件归档 + 默认批次策略：用于验证跨重启的检查点与热区重建。 */
    private static ContextManager persistentManager(Path archiveDir) {
        return new ContextManager(ContextPolicy.defaults(80_000),
                new com.hiox.agent.context.InMemoryToolResultStore(Duration.ofHours(2), 8_000_000, 1_000_000),
                ContextSummarizer.extractive(), ContextCompactors.defaults(),
                new FileContextArchive(archiveDir), ContextTokenCounter.estimated());
    }

    private static ContextManager manager(ContextPolicy policy, List<ContextCompactor> compactors) {
        return new ContextManager(policy, ContextManager.defaults(policy.inputTokenBudget()).results(),
                ContextSummarizer.extractive(), compactors);
    }

    private static Fixture fixture(Script model, ContextManager manager, AgentTool... registeredTools) {
        var repo = new SessionRepository.InMemory();
        return fixture(repo, repo.create("user", "test"), model, manager, registeredTools);
    }

    private static Fixture fixture(SessionRepository repo, SessionState session, Script model,
                                   ContextManager manager, AgentTool... registeredTools) {
        var tools = new ToolRegistry();
        for (var tool : registeredTools) tools.register(tool);
        var channel = new EventChannel(null);
        channel.seedSeq(session.id(), session.history().stream().mapToLong(t -> t.turnSeq()).max().orElse(0));
        var received = new CopyOnWriteArrayList<SequencedEvent>();
        channel.subscribe(session.id(), received::add);
        var engine = new TurnEngine(repo, channel, model, tools, new SandboxedToolExecutor(tools),
                new PreprocessPipeline(List.of()), new ExtensionRegistry(),
                new TurnEngine.Policies(8, Duration.ofSeconds(15), Duration.ofSeconds(2),
                        manager.policy().inputTokenBudget()),
                SkillRegistry.empty(), SpanSink.NOOP, manager);
        return new Fixture(repo, session.id(), engine, received);
    }

    private record Fixture(SessionRepository repo, String sessionId, TurnEngine engine,
                           List<SequencedEvent> received) {
        SessionState state() { return repo.find(sessionId).orElseThrow(); }
        void handle(String query) { engine.handle(sessionId, UserInput.text(query, "message-" + query.hashCode())); }
    }

    /** 播种轮数取默认策略的批次水位（max(12, 2×retainedTurns)），确保压缩在首个回合内可触发。 */
    private static final int SEED_TURNS = 12;

    private static void seedHistory(Fixture fx, int charsPerMessage) {
        for (int i = 1; i <= SEED_TURNS; i++) {
            fx.state().addTurn("旧问题-" + i + "测".repeat(charsPerMessage),
                    "旧回答-" + i + "量".repeat(charsPerMessage), i);
        }
        fx.repo.save(fx.state());
    }

    private static int tokens(ChatRequest request, ContextPolicy policy) {
        return TokenEstimator.estimate(request.messages(), request.tools(), policy.imageTokens());
    }

    private static void assertBudgeted(ChatRequest request, ContextPolicy policy, int modelWindow) {
        int hardLimit = Math.min(policy.inputTokenBudget(), modelWindow - policy.outputTokens() - policy.safetyTokens());
        assertTrue(tokens(request, policy) <= hardLimit,
                () -> "请求估算 " + tokens(request, policy) + " tokens，超过预算 " + hardLimit);
        assertEquals(Integer.valueOf(policy.outputTokens()), request.maxTokens(), "输出必须使用策略预留配额");
    }

    private static void assertProtected(ChatRequest request, String query) {
        assertEquals(AgentMessage.system(new SystemPromptAssembler().assemble()), request.messages().getFirst(),
                "系统指令必须逐字保持");
        assertEquals(1, request.messages().stream().filter(m -> m.equals(AgentMessage.user(query))).count(),
                "最新用户问题必须完整保留且不能重复");
    }

    private static void assertShrunk(ChatRequest before, ChatRequest after, ContextPolicy policy) {
        assertTrue(tokens(after, policy) < tokens(before, policy), "恢复请求 token 数必须严格缩小");
        assertTrue(allText(after).length() < allText(before).length(), "不能用原始大请求盲目重试");
        assertEquals(before.messages().getFirst(), after.messages().getFirst());
        assertEquals(before.tools(), after.tools(), "压缩上下文不应改变工具声明");
    }

    private static void assertToolPairs(ChatRequest request) {
        var pending = new HashSet<String>();
        for (var message : request.messages()) {
            if (message.role() == AgentMessage.Role.TOOL) {
                assertTrue(pending.remove(message.toolCallId()), "不允许孤立或重复的工具结果");
            } else {
                assertTrue(pending.isEmpty(), "工具调用与结果之间不能插入其他消息");
                for (var use : message.toolUses()) assertTrue(pending.add(use.id()));
            }
        }
        assertTrue(pending.isEmpty(), "请求不能包含缺少结果的工具调用");
    }

    private static <T extends AgentEvent> List<T> events(Fixture fx, Class<T> type) {
        return fx.received.stream().map(SequencedEvent::payload).filter(type::isInstance).map(type::cast).toList();
    }

    private static void assertCompletedAndUnlocked(Fixture fx, String reason) {
        assertEquals(1, events(fx, AgentEvent.TurnCompleted.class).size(), "每回合只能完成一次");
        assertEquals(reason, assertInstanceOf(AgentEvent.TurnCompleted.class,
                fx.received.getLast().payload()).finishReason());
        boolean acquired = fx.repo.tryLockTurn(fx.sessionId);
        try {
            assertTrue(acquired, "回合结束必须释放 session 锁");
        } finally {
            if (acquired) fx.repo.unlockTurn(fx.sessionId);
        }
    }

    private static void assertSuccessful(Fixture fx) {
        assertTrue(events(fx, AgentEvent.TurnDegraded.class).isEmpty(), () -> "不应降级：" + fx.received);
        assertCompletedAndUnlocked(fx, "stop");
    }

    private static void assertContextDegraded(Fixture fx) {
        var degraded = events(fx, AgentEvent.TurnDegraded.class);
        assertEquals(1, degraded.size());
        assertEquals("CONTEXT_LIMIT", degraded.getFirst().code());
        assertCompletedAndUnlocked(fx, "degraded");
    }

    private static String allText(ChatRequest request) {
        return request.messages().stream().map(AgentMessage::safeText).reduce("", (a, b) -> a + "\n" + b);
    }

    private static String memoryText(ChatRequest request) {
        return request.messages().stream().filter(m -> m.role() == AgentMessage.Role.SUMMARY
                        || m.safeText().contains("<session_context ") || m.safeText().contains("<compacted_context>"))
                .map(AgentMessage::safeText).reduce("", (a, b) -> a + "\n" + b);
    }

    private static String question(int turn) { return "QUESTION-%02d-END".formatted(turn); }
    private static String answer(int turn) { return "ANSWER-%02d-END".formatted(turn); }

    private static List<Step> answers(int first, int last) {
        var steps = new ArrayList<Step>();
        for (int i = first; i <= last; i++) steps.add(text(answer(i)));
        return steps;
    }

    private static ProviderFailure overflow() {
        return ProviderFailure.of(ProviderFailure.Kind.CONTEXT_OVERFLOW, "context-script", "context_length_exceeded");
    }

    @FunctionalInterface
    private interface Step {
        void emit(ChatStreamHandler handler);
    }

    private static Step text(String text) {
        return h -> {
            h.onEvent(new ChatEvent.ContentDelta(text));
            h.onEvent(new ChatEvent.Finish(FinishReason.STOP, USAGE));
            h.onComplete(MODEL, USAGE);
        };
    }

    private static Step tool(String callId) {
        return h -> {
            h.onEvent(new ChatEvent.ToolCallReady(0, callId, TOOL_NAME, "{}"));
            h.onEvent(new ChatEvent.Finish(FinishReason.TOOL_CALLS, USAGE));
            h.onComplete(MODEL, USAGE);
        };
    }

    private static final class Script implements ChatModelClient {
        private final int window;
        private final List<Step> steps;
        private final List<ChatRequest> requests = new ArrayList<>();

        private Script(int window, List<Step> steps) {
            this.window = window;
            this.steps = List.copyOf(steps);
        }

        @Override
        public ModelDescriptor descriptor() { return MODEL; }

        @Override
        public int contextWindow() { return window; }

        @Override
        public ChatCallHandle stream(ChatRequest request, Duration timeout, ChatStreamHandler handler) {
            int index = requests.size();
            requests.add(request);
            if (index >= steps.size()) {
                handler.onError(new IllegalStateException("脚本耗尽，出现额外模型调用：" + (index + 1)));
            } else {
                steps.get(index).emit(handler);
            }
            return ChatCallHandle.noop();
        }
    }

    private static final class CountingTool implements AgentTool {
        private final String observation;
        private final AtomicInteger executions = new AtomicInteger();

        private CountingTool(String observation) { this.observation = observation; }

        @Override
        public ToolSpec spec() { return new ToolSpec(TOOL_NAME, "本地测试工具", JsonSchemaBuilder.object()); }

        @Override
        public ToolSpec.Policy policy() { return new ToolSpec.Policy(2_000, 1, 100_000, false); }

        @Override
        public ToolResult execute(ToolContext context, JsonNode args) {
            executions.incrementAndGet();
            return ToolResult.text(observation);
        }
    }

    private static final class BudgetedHistory implements ContextCompactor {
        @Override
        public String name() { return "test-budgeted-history"; }

        @Override
        public ContextFrame compact(ContextFrame frame, Support support) {
            var result = frame;
            while (!support.fits(result) && !result.history().isEmpty()) {
                result = new ContextFrame(result.prefix(), result.history().subList(1, result.history().size()),
                        result.summary(), result.prelude(), result.query(), result.exchanges());
            }
            return result;
        }
    }
}
