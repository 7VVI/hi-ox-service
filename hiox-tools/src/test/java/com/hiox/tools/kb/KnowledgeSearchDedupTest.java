package com.hiox.tools.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.retrieve.HybridFusion;
import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.agent.retrieve.Retriever;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检索词去重 + 结果缓存的端到端约束（代码层，不依赖模型自觉）：
 * 同一关键词第二次调用不得触达检索层（Retriever 计数断言），直接返回缓存证据。
 */
class KnowledgeSearchDedupTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 计数假检索器：每次 search 计数 +1，返回一条高分证据。 */
    private static final class CountingRetriever implements Retriever {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public List<RetrievedChunk> search(String query, int topK, Duration budget) {
            calls.incrementAndGet();
            return List.of(new RetrievedChunk("d1", "手册", "无人船电池续航的正文内容", 1, 0.9));
        }
    }

    private static ToolContext ctx(String sessionId, String userText) {
        SessionRepository repo = new SessionRepository.InMemory();
        SessionState s = repo.create("u", "web");
        return ToolContext.of(sessionId, "t1", s, userText);
    }

    @Test
    void repeatedExactQueryServedFromCacheWithoutRetrieval() throws Exception {
        var registry = new ExtensionRegistry();
        var retriever = new CountingRetriever();
        registry.registerExplicit(retriever, Retriever.class, 20, "*", "test.rag");
        var tool = new KnowledgeSearchTool(registry,
                new HybridFusion(com.hiox.model.rerank.RerankClient.noop(), 60, 24, 0.30d, 0.45d));

        var args = JSON.readTree("{\"query\": \"无人船电池\"}");
        ToolResult first = tool.execute(ctx("s-cache-1", "无人船电池续航怎么办"), args);
        assertEquals(1, retriever.calls.get(), "首次调用应真正检索一次");
        assertTrue(first.observation().contains("找到 1 条证据"), first.observation());

        // 同一会话重复同一关键词：不触达检索层，直接返回缓存证据
        ToolResult second = tool.execute(ctx("s-cache-1", "再检索一下无人船电池"), args);
        assertEquals(1, retriever.calls.get(), "重复调用不得再次触达检索层");
        assertTrue(second.observation().contains("未重复检索"), second.observation());
        assertTrue(second.observation().contains("无人船电池续航的正文内容"),
                "缓存应携带原证据内容，模型无需依赖上下文记忆");
    }

    @Test
    void topicVariantAlsoServedFromCache() throws Exception {
        var registry = new ExtensionRegistry();
        var retriever = new CountingRetriever();
        registry.registerExplicit(retriever, Retriever.class, 20, "*", "test.rag");
        var tool = new KnowledgeSearchTool(registry,
                new HybridFusion(com.hiox.model.rerank.RerankClient.noop(), 60, 24, 0.30d, 0.45d));

        tool.execute(ctx("s-cache-2", "无人船电池续航怎么办"),
                JSON.readTree("{\"query\": \"无人船电池\"}"));
        // 主题变体（超集）：同被拦截走缓存
        ToolResult variant = tool.execute(ctx("s-cache-2", "无人船电池的提示词怎么写"),
                JSON.readTree("{\"query\": \"无人船电池提示词\"}"));
        assertEquals(1, retriever.calls.get(), "主题变体不得再次触达检索层");
        assertTrue(variant.observation().contains("无人船电池续航的正文内容"),
                "变体应命中同主题缓存证据");
    }

    @Test
    void differentSessionHasIndependentCache() throws Exception {
        var registry = new ExtensionRegistry();
        var retriever = new CountingRetriever();
        registry.registerExplicit(retriever, Retriever.class, 20, "*", "test.rag");
        var tool = new KnowledgeSearchTool(registry,
                new HybridFusion(com.hiox.model.rerank.RerankClient.noop(), 60, 24, 0.30d, 0.45d));

        var args = JSON.readTree("{\"query\": \"无人船电池\"}");
        tool.execute(ctx("s-a", "无人船电池"), args);
        tool.execute(ctx("s-b", "无人船电池"), args);
        assertEquals(2, retriever.calls.get(), "不同会话各自独立检索（缓存按会话隔离）");
    }
}
