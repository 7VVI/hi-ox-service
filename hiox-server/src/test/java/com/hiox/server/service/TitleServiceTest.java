package com.hiox.server.service;

import com.hiox.server.service.impl.TitleServiceImpl;

import com.hiox.agent.context.archive.ContextArchive;
import com.hiox.agent.context.archive.InMemoryContextArchive;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.title.TitleGenerator;
import com.hiox.common.spi.Capability;
import com.hiox.model.chat.AgentMessage;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 标题编排：同步落兜底 → 异步 LLM 升级；LLM 失败/熔断滑落回兜底策略。
 * 首轮原文取自 append-only 归档（标题是派生展示数据，不读投影缓存）。
 */
class TitleServiceTest {

    private static final String FIRST_TURN = "帮我查HT-2000的续航参数";

    @Capability(value = TitleGenerator.class, priority = 10)
    static final class LlmStub implements TitleGenerator {
        final boolean fail;
        int calls;

        LlmStub(boolean fail) {
            this.fail = fail;
        }

        @Override
        public String name() {
            return "llm-stub";
        }

        @Override
        public String generateTitle(String firstTurnText, Duration timeout) {
            calls++;
            if (fail) {
                throw new IllegalStateException("llm down");
            }
            return "LLM 总结标题";
        }
    }

    @Capability(value = TitleGenerator.class, priority = 900)
    static final class TruncateStub implements TitleGenerator {
        @Override
        public String name() {
            return "truncate-stub";
        }

        @Override
        public String generateTitle(String firstTurnText, Duration timeout) {
            return firstTurnText == null ? "" : firstTurnText.substring(0, Math.min(5, firstTurnText.length()));
        }
    }

    /** 首轮只写归档 + 会话元数据；仓储不再持有原文。 */
    private String newConversation(SessionRepository repo, ContextArchive archive) {
        var s = repo.create("u1", "web");
        archive.append(s.id(), new ContextArchive.Turn(1, FIRST_TURN, "好的，这是参数…",
                List.of(AgentMessage.user(FIRST_TURN), AgentMessage.assistant("好的，这是参数…"))));
        repo.save(s);
        return s.id();
    }

    @Test
    void llmSuccessUpgradesFallbackTitle() throws Exception {
        var repo = new SessionRepository.InMemory();
        var archive = new InMemoryContextArchive();
        String cid = newConversation(repo, archive);
        var llm = new LlmStub(false);
        var svc = new TitleServiceImpl(repo, List.of(llm, new TruncateStub()), archive);

        svc.onFirstTurnCompleted(cid).get(5, TimeUnit.SECONDS);

        assertEquals("LLM 总结标题", repo.find(cid).orElseThrow().title());
        assertEquals(1, llm.calls);
    }

    @Test
    void llmFailureKeepsFallbackTitle() throws Exception {
        var repo = new SessionRepository.InMemory();
        var archive = new InMemoryContextArchive();
        String cid = newConversation(repo, archive);
        var svc = new TitleServiceImpl(repo, List.of(new LlmStub(true), new TruncateStub()), archive);

        svc.onFirstTurnCompleted(cid).get(5, TimeUnit.SECONDS);

        assertEquals("帮我查HT", repo.find(cid).orElseThrow().title());
    }

    @Test
    void circuitOpensSkipsLlmForLaterConversations() throws Exception {
        var repo = new SessionRepository.InMemory();
        var archive = new InMemoryContextArchive();
        var llm = new LlmStub(true);
        var svc = new TitleServiceImpl(repo, List.of(llm, new TruncateStub()), archive);

        // 3 个会话连续失败 → 熔断打开（3 样本、失败率 100%）
        for (int i = 0; i < 3; i++) {
            svc.onFirstTurnCompleted(newConversation(repo, archive)).get(5, TimeUnit.SECONDS);
        }
        int callsAfterOpen = llm.calls;

        // 第 4 个会话：LLM 被熔断跳过，直接落兜底标题
        String cid4 = newConversation(repo, archive);
        svc.onFirstTurnCompleted(cid4).get(5, TimeUnit.SECONDS);

        assertEquals(callsAfterOpen, llm.calls, "熔断打开后不再调用 LLM");
        assertEquals("帮我查HT", repo.find(cid4).orElseThrow().title());
    }

    @Test
    void titledConversationIsSkipped() throws Exception {
        var repo = new SessionRepository.InMemory();
        var archive = new InMemoryContextArchive();
        String cid = newConversation(repo, archive);
        var llm = new LlmStub(false);
        var svc = new TitleServiceImpl(repo, List.of(llm, new TruncateStub()), archive);

        svc.onFirstTurnCompleted(cid).get(5, TimeUnit.SECONDS);
        svc.onFirstTurnCompleted(cid).get(5, TimeUnit.SECONDS);

        assertEquals(1, llm.calls, "已持有标题的会话幂等跳过");
        assertEquals("LLM 总结标题", repo.find(cid).orElseThrow().title());
    }

    @Test
    void unknownConversationYieldsNullTitle() {
        var svc = new TitleServiceImpl(new SessionRepository.InMemory(), List.of(new TruncateStub()),
                new InMemoryContextArchive());
        assertEquals(null, svc.titleOf("conv_missing"));
    }
}
