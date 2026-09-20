package com.hiox.agent.context;

import com.hiox.agent.context.archive.ContextArchive;
import com.hiox.agent.context.archive.FileContextArchive;
import com.hiox.agent.context.archive.InMemoryContextArchive;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.ReadToolResultTool;
import com.hiox.agent.tool.RecallRawTool;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ToolDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 只验证记忆协议和确定性合并，不将 scripted summarizer 的成功声称为真实 LLM 语义保证。 */
@Timeout(90)
class ConversationMemoryTest {
    private static final String SID = "memory-session";
    private static final String SYSTEM = new SystemPromptAssembler().assemble();
    private static final String GOAL = "只修改测试；不得连接外部网络、LLM 或 DB";
    private static final String DECISION = "决定使用 Leaf 发号，因为主键不能自增";
    private static final String ISSUE = "BUG-42 checkpoint CAS 冲突仍未解决，等待复现";
    private static final String REFERENCE = "D:/work/project/application.yml 配置 hiox.graph.enabled=false";
    private static final String FIRST = "GOAL: " + GOAL + "\nDECISION: " + DECISION
            + "\nISSUE: " + ISSUE + "\nREFERENCE: " + REFERENCE;

    @TempDir Path tmp;

    @Test
    void threeHundredSixtyTurnsKeepMergedFactsAndBoundEveryRequestAcrossRestarts() throws Exception {
        var policy = ContextPolicy.defaults(24_000);
        assertEquals(6, policy.retainedTurns());
        assertEquals(6000, policy.summaryChars());
        var summarizer = new MergingSummarizer();
        Path directory = tmp.resolve("long-conversation");
        ContextArchive archive = new FileContextArchive(directory);
        var manager = manager(policy, archive, summarizer, ContextTokenCounter.estimated());
        var state = state();
        var originals = new ArrayList<ContextArchive.Turn>();
        var assembler = new ContextAssembler();
        int requests = 0;
        for (int seq = 1; seq <= 360; seq++) {
            manager.memory().restore(state, 10_000);
            String query = seq == 1 ? FIRST : "好的\nCURRENT-QUERY-" + seq;
            var assembled = assembler.assemble(state, SYSTEM, "固定技能目录", List.of(), query, List.of());
            var window = manager.open(assembled);
            var tools = declarations(manager);
            var original = new ArrayList<>(assembled.toRequest());
            var initial = manager.prepare(SID, window, original, tools, 40_000, 0, 10_000);
            assertRequest(initial, query, policy);
            requests++;
            if (seq > 12) assertFactsInRequest(initial.request());

            String callId = "raw-call-" + seq;
            var call = AgentMessage.assistantWithTools("核对", List.of(
                    new AgentMessage.ToolUse(callId, "local_check", "{\"seq\":" + seq + "}")));
            var result = AgentMessage.tool(callId, "{\"success\":true,\"message\":\"已读取但 BUG-42 未解决\"}");
            original.add(call);
            original.add(result);
            var followup = manager.prepare(SID, window, original, tools, 40_000, 0, 10_000);
            assertRequest(followup, query, policy);
            assertTrue(followup.request().messages().contains(result));
            requests++;

            var turn = new ContextArchive.Turn(seq, query, "好的", List.of(
                    AgentMessage.user(query), call, result, AgentMessage.assistant("好的")));
            originals.add(turn);
            manager.memory().record(state, turn, 10_000);
            assertTrue(state.history().size() < policy.maintenanceTurns());
            if (seq >= 12) {
                assertFacts(assertSchema(state.rollingSummary(), policy.summaryChars()));
                var checkpoint = archive.latest(SID).orElseThrow();
                assertTrue(checkpoint.valid());
                assertEquals(state.rollingSummary(), checkpoint.summary());
                assertEquals(checkpoint.coveredThroughTurnSeq() + 1, state.history().getFirst().turnSeq());
            }
            if (seq % 60 == 0) {
                String committed = state.rollingSummary();
                var hot = List.copyOf(state.history());
                int calls = summarizer.inputs.size();
                archive = new FileContextArchive(directory);
                manager = manager(policy, archive, summarizer, ContextTokenCounter.estimated());
                state = state(); // 不复制任何热区/摘要，只依赖文件中的 checkpoint + active raw。
                manager.memory().restore(state, 10_000);
                assertEquals(committed, state.rollingSummary());
                assertEquals(hot, List.copyOf(state.history()));
                assertEquals(calls, summarizer.inputs.size(), "正常重启不能无条件再次摘要");
            }
        }
        assertEquals(720, requests);
        assertEquals(59, summarizer.inputs.size(), "12 轮首次压缩，之后每 6 轮一次而非每轮调用");
        assertEquals(59, archive.latest(SID).orElseThrow().version());
        assertEquals(originals, readAll(archive), "压缩和重启不能改写或丢失 raw/tool 消息");
        for (int i = 0; i < summarizer.inputs.size(); i++) {
            var input = summarizer.inputs.get(i);
            assertEquals(6, input.messages().stream().filter(m ->
                    m.safeText().startsWith("[历史原文 turn_seq=")).count());
            if (i > 0) assertFacts(CompactedContext.parse(input.previous()));
            long lastCovered = 6L * (i + 1);
            assertFalse(input.messages().stream().anyMatch(m -> m.safeText().contains(
                    "CURRENT-QUERY-" + (lastCovered + 6) + "\n")));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 6, 8})
    void countWatermarkCompactsBatchesInsteadOfEveryTurn(int retained) {
        var policy = policy(100_000, retained, 6000);
        var archive = new InMemoryContextArchive();
        var summarizer = new MergingSummarizer();
        var memory = manager(policy, archive, summarizer, ContextTokenCounter.estimated()).memory();
        var state = state();
        int threshold = Math.max(12, 2 * retained);
        for (int seq = 1; seq < threshold; seq++) memory.record(state, turn(seq), 10_000);
        for (int i = 0; i < 4; i++) memory.maintain(state, 10_000);
        assertEquals(0, summarizer.inputs.size());
        assertTrue(archive.latest(SID).isEmpty());
        memory.record(state, turn(threshold), 10_000);
        assertEquals(retained, state.history().size());
        assertEquals(1, summarizer.inputs.size());
        assertEquals(threshold - retained, archive.latest(SID).orElseThrow().coveredThroughTurnSeq());
        for (int seq = threshold + 1; seq < 2 * threshold - retained; seq++) {
            memory.record(state, turn(seq), 10_000);
            assertEquals(1, summarizer.inputs.size());
        }
        memory.record(state, turn(2 * threshold - retained), 10_000);
        assertEquals(2, summarizer.inputs.size());
        assertEquals(retained, state.history().size());
    }

    @Test
    void tokenWatermarkCanCompactBeforeCountWatermarkUsingInjectedCounter() {
        var policy = policy(1000, 6, 6000);
        var archive = new InMemoryContextArchive();
        var calls = new AtomicInteger();
        ContextTokenCounter counter = (messages, tools, imageTokens) -> {
            calls.incrementAndGet();
            assertTrue(tools.isEmpty());
            assertEquals(policy.imageTokens(), imageTokens);
            return messages.size() / 2 >= 7 ? 801 : 800;
        };
        var summarizer = new MergingSummarizer();
        var memory = manager(policy, archive, summarizer, counter).memory();
        var state = state();
        for (int seq = 1; seq <= 6; seq++) memory.record(state, turn(seq), 10_000);
        assertEquals(0, summarizer.inputs.size());
        memory.record(state, turn(7), 10_000);
        assertEquals(7, calls.get());
        assertEquals(1, summarizer.inputs.size());
        assertEquals(6, state.history().size());
        assertEquals(1, archive.latest(SID).orElseThrow().coveredThroughTurnSeq());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedCommitCannotPublishSummaryAndRawCanBeReplayed(boolean throwsFailure) {
        var archive = new CommitGate();
        var summarizer = new MergingSummarizer();
        var memory = manager(ContextPolicy.defaults(24_000), archive, summarizer,
                ContextTokenCounter.estimated()).memory();
        var state = state();
        for (int seq = 1; seq <= 17; seq++) memory.record(state, turn(seq), 10_000);
        String committed = state.rollingSummary();
        var checkpoint = archive.latest(SID).orElseThrow();
        archive.reject = true;
        archive.throwsFailure = throwsFailure;
        var update = new ContextArchive.Turn(18, "DECISION: 新决定尚未提交", "好的",
                List.of(AgentMessage.user("DECISION: 新决定尚未提交"), AgentMessage.assistant("好的")));
        assertDoesNotThrow(() -> memory.record(state, update, 10_000));
        assertEquals(committed, state.rollingSummary());
        assertEquals(checkpoint, archive.latest(SID).orElseThrow());
        assertEquals(12, state.history().size(), "CAS 失败不能淘汰待压缩源");
        assertEquals(update, archive.read(SID, 17, 1).getFirst(), "原文先于 checkpoint 提交");
        assertTrue(archive.lastAttempt.valid());
        assertEquals(checkpoint.version() + 1, archive.lastAttempt.version());
        assertNotEquals(checkpoint.sourceDigest(), archive.lastAttempt.sourceDigest());
        archive.reject = false;
        var restarted = state();
        assertDoesNotThrow(() -> memory.restore(restarted, 10_000));
        assertEquals(6, restarted.history().size());
        assertEquals(2, archive.latest(SID).orElseThrow().version());
        assertEquals(18, readAll(archive).size());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void corruptCheckpointChecksumFallsBackAndRebuildsFromUnchangedRaw(int corruptCopies) throws Exception {
        Path directory = tmp.resolve("corrupt-" + corruptCopies);
        var archive = new FileContextArchive(directory);
        var summarizer = new MergingSummarizer();
        var memory = manager(ContextPolicy.defaults(24_000), archive, summarizer,
                ContextTokenCounter.estimated()).memory();
        var state = state();
        for (int seq = 1; seq <= 24; seq++) memory.record(state, turn(seq), 10_000);
        var originals = readAll(archive);
        var rawBytes = new LinkedHashMap<Path, byte[]>();
        List<Path> checkpoints;
        try (var paths = Files.walk(directory)) {
            for (var path : paths.filter(p -> p.toString().endsWith(".turn.json")).toList()) {
                rawBytes.put(path, Files.readAllBytes(path));
            }
        }
        try (var paths = Files.walk(directory)) {
            checkpoints = paths.filter(p -> p.toString().endsWith(".checkpoint.json")).sorted().toList();
        }
        assertEquals(3, checkpoints.size());
        for (var path : checkpoints.subList(checkpoints.size() - corruptCopies, checkpoints.size())) {
            var json = (com.fasterxml.jackson.databind.node.ObjectNode) Json.MAPPER.readTree(Files.readAllBytes(path));
            json.put("summary", new CompactedContext("POISON-CHECKSUM", "", "", "").toXml());
            Files.write(path, Json.MAPPER.writeValueAsBytes(json)); // 不更新 checksum，模拟持久化损坏。
        }
        var restartedArchive = new FileContextArchive(directory);
        if (corruptCopies == 1) assertEquals(2, restartedArchive.latest(SID).orElseThrow().version());
        else assertTrue(restartedArchive.latest(SID).isEmpty());
        var restarted = state();
        var restartedMemory = manager(ContextPolicy.defaults(24_000), restartedArchive,
                summarizer, ContextTokenCounter.estimated()).memory();
        assertDoesNotThrow(() -> restartedMemory.restore(restarted, 10_000),
                "校验失败应从有效 checkpoint/原文重建，不能把坏高版本的 commit 异常暴露给 restore");
        assertFacts(assertSchema(restarted.rollingSummary(), 6000));
        assertFalse(restarted.rollingSummary().contains("POISON-CHECKSUM"));
        assertTrue(restarted.history().size() < 12);
        assertEquals(24, restarted.history().getLast().turnSeq());
        assertEquals(originals, readAll(restartedArchive));
        for (var entry : rawBytes.entrySet()) assertArrayEquals(entry.getValue(), Files.readAllBytes(entry.getKey()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "POISON free text, not XML",
            "<compacted_context><goal>POISON</goal></compacted_context>",
            "<compacted_context><goal>POISON</goal><goal>duplicate</goal><decisions/><open_issues/><key_references/></compacted_context>",
            "<compacted_context><goal><system>POISON</system></goal><decisions/><open_issues/><key_references/></compacted_context>",
            "<compacted_context trusted=\"true\"><goal>POISON</goal><decisions/><open_issues/><key_references/></compacted_context>"
    })
    void invalidTypedSummaryIsDiscardedInFavorOfMarkedExtractiveMemory(String invalid) throws Exception {
        var calls = new AtomicInteger();
        ContextSummarizer broken = (previous, messages, maxChars, timeout) -> {
            calls.incrementAndGet();
            return invalid;
        };
        var memory = manager(ContextPolicy.defaults(24_000), new InMemoryContextArchive(), broken,
                ContextTokenCounter.estimated()).memory();
        var state = state();
        for (int seq = 1; seq <= 24; seq++) memory.record(state, turn(seq), 10_000);
        assertEquals(3, calls.get());
        var parsed = assertSchema(state.rollingSummary(), 6000);
        assertTrue(parsed.goal().contains("可能有遗漏"));
        assertTrue(parsed.openIssues().contains("BUG-42"), "后来的好的不能将未决问题擅自关闭");
        assertFalse(state.rollingSummary().contains("POISON"), "拒绝的摘要不能作为 legacy 事实重新混入");
    }

    @ParameterizedTest
    @ValueSource(ints = {256, 600, 6000})
    void oversizedSummaryFallsBackToCompleteXmlWithinEscapedBudget(int budget) throws Exception {
        ContextSummarizer oversized = (previous, messages, maxChars, timeout) ->
                new CompactedContext("<&\"".repeat(7000), "", "", "").toXml();
        var memory = manager(policy(24_000, 6, budget), new InMemoryContextArchive(), oversized,
                ContextTokenCounter.estimated()).memory();
        var state = state();
        for (int seq = 1; seq <= 12; seq++) memory.record(state, turn(seq), 10_000);
        var parsed = assertSchema(state.rollingSummary(), budget);
        assertTrue(parsed.goal().contains("可能有遗漏"));
    }

    private static ContextPolicy policy(int budget, int retained, int summaryChars) {
        return new ContextPolicy(budget, 512, 256, 0.8, retained, 4000, 800, summaryChars,
                3, Duration.ofSeconds(5), 2048);
    }

    private static ContextManager manager(ContextPolicy policy, ContextArchive archive,
                                          ContextSummarizer summarizer, ContextTokenCounter counter) {
        return new ContextManager(policy, new InMemoryToolResultStore(Duration.ofHours(1), 1_000_000, 200_000),
                summarizer, ContextCompactors.defaults(), archive, counter);
    }

    private static SessionState state() { return new SessionState(SID, "user", "test"); }

    private static ContextArchive.Turn turn(long seq) {
        String user = seq == 1 ? FIRST : "好的";
        return new ContextArchive.Turn(seq, user, "好的", List.of(AgentMessage.user(user), AgentMessage.assistant("好的")));
    }

    private static List<ContextArchive.Turn> readAll(ContextArchive archive) {
        var all = new ArrayList<ContextArchive.Turn>();
        long after = -1;
        while (true) {
            var page = archive.read(SID, after, 50);
            if (page.isEmpty()) return List.copyOf(all);
            assertTrue(page.size() <= 50);
            for (var turn : page) {
                assertTrue(turn.turnSeq() > after);
                after = turn.turnSeq();
                all.add(turn);
            }
        }
    }

    private static List<ToolDeclaration> declarations(ContextManager manager) {
        var registry = new ToolRegistry();
        registry.register(new RecallRawTool(manager.memory().archive()));
        registry.register(new ReadToolResultTool(manager.results()));
        var result = new ArrayList<>(registry.declarations());
        result.add(new ToolDeclaration("local_check", "本地脚本核对", JsonSchemaBuilder.object()));
        return List.copyOf(result);
    }

    private static void assertRequest(ContextManager.Prepared prepared, String query, ContextPolicy policy) {
        var request = prepared.request();
        assertEquals(AgentMessage.system(SYSTEM), request.messages().getFirst());
        assertEquals(1, request.messages().stream().filter(m -> m.equals(AgentMessage.user(query))).count());
        assertEquals(policy.outputTokens(), request.maxTokens());
        assertEquals(TokenEstimator.estimate(request.messages(), request.tools(), policy.imageTokens()), prepared.estimatedTokens());
        assertTrue(prepared.estimatedTokens() <= prepared.budgetTokens());
        assertDoesNotThrow(() -> ContextManager.validate(request.messages()));
        assertTrue(request.messages().stream().filter(m -> m.safeText().contains("<compacted_context>"))
                .allMatch(m -> m.role() == AgentMessage.Role.USER), "结构化记忆以用户数据消息注入而非 system");
    }

    private static void assertFactsInRequest(ChatRequest request) {
        String memory = request.messages().stream().map(AgentMessage::safeText)
                .filter(s -> s.contains("<compacted_context>")).findFirst().orElseThrow();
        assertFacts(CompactedContext.parse(memory.substring(memory.indexOf("<compacted_context>"))));
    }

    private static CompactedContext assertSchema(String xml, int budget) throws Exception {
        assertTrue(xml.length() <= budget, "必须按转义后完整 XML 长度计预算");
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var root = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml))).getDocumentElement();
        assertEquals("compacted_context", root.getTagName());
        assertEquals(0, root.getAttributes().getLength());
        var names = new ArrayList<String>();
        for (var child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element) {
                names.add(element.getTagName());
                assertEquals(0, element.getElementsByTagName("*").getLength());
            }
        }
        assertEquals(List.of("goal", "decisions", "open_issues", "key_references"), names);
        return CompactedContext.parse(xml);
    }

    private static void assertFacts(CompactedContext parsed) {
        assertTrue(parsed.goal().contains(GOAL));
        assertTrue(parsed.decisions().contains(DECISION));
        assertTrue(parsed.openIssues().contains(ISSUE));
        assertTrue(parsed.keyReferences().contains(REFERENCE));
    }

    private record SummaryInput(String previous, List<AgentMessage> messages) { }

    /** 只合并输入中显式标注的事实；不能凭常量补回丢失的事实，也不推断“好的”表示关闭问题。 */
    private static final class MergingSummarizer implements ContextSummarizer {
        private final List<SummaryInput> inputs = new CopyOnWriteArrayList<>();

        @Override
        public String summarize(String previous, List<AgentMessage> messages, int maxChars, Duration timeout) {
            inputs.add(new SummaryInput(previous, List.copyOf(messages)));
            var fields = List.of(new LinkedHashSet<String>(), new LinkedHashSet<String>(),
                    new LinkedHashSet<String>(), new LinkedHashSet<String>());
            if (!previous.isBlank()) {
                var old = CompactedContext.parse(previous);
                var values = List.of(old.goal(), old.decisions(), old.openIssues(), old.keyReferences());
                for (int i = 0; i < 4; i++) values.get(i).lines().filter(s -> !s.isBlank()).forEach(fields.get(i)::add);
            }
            var prefixes = List.of("GOAL: ", "DECISION: ", "ISSUE: ", "REFERENCE: ");
            for (var message : messages) {
                for (var line : message.safeText().lines().toList()) {
                    for (int i = 0; i < 4; i++) {
                        if (line.startsWith(prefixes.get(i))) fields.get(i).add(line.substring(prefixes.get(i).length()));
                    }
                }
            }
            return new CompactedContext(String.join("\n", fields.get(0)), String.join("\n", fields.get(1)),
                    String.join("\n", fields.get(2)), String.join("\n", fields.get(3))).toXml();
        }
    }

    private static final class CommitGate implements ContextArchive {
        private final ContextArchive delegate = new InMemoryContextArchive();
        private boolean reject;
        private boolean throwsFailure;
        private Checkpoint lastAttempt;
        @Override public void append(String sid, Turn turn) { delegate.append(sid, turn); }
        @Override public List<Turn> read(String sid, long after, int limit) { return delegate.read(sid, after, limit); }
        @Override public Optional<Checkpoint> latest(String sid) { return delegate.latest(sid); }
        @Override public void supersede(String sid, long seq) { delegate.supersede(sid, seq); }
        @Override public boolean commit(String sid, long expectedVersion, Checkpoint next) {
            lastAttempt = next;
            assertFalse(delegate.read(sid, next.coveredThroughTurnSeq() - 1, 1).isEmpty());
            if (reject && throwsFailure) throw new IllegalStateException("local injected commit failure");
            return !reject && delegate.commit(sid, expectedVersion, next);
        }
    }
}
