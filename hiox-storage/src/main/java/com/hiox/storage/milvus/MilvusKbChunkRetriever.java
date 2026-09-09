package com.hiox.storage.milvus;

import com.hiox.agent.retrieve.RetrievedChunk;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Milvus KB 分块检索器（知识库语义检索路）：
 * query 向量化 → kb_knowledge 向量检索 → 相似度阈值过滤。
 *
 * <p>命中的分块以 {@link RetrievedChunk} 形式进入证据预取通道；
 * 与 MySQL FULLTEXT 关键词路互补，同块命中由预取步骤按 docId+snippet 去重。</p>
 */
public class MilvusKbChunkRetriever implements com.hiox.agent.retrieve.Retriever {

    /**
     * 原始 COSINE 相似度命中阈值。KB 分块是长文本，语义相似度天然低于
     * FAQ 的"问对问"匹配（0.55），故放宽到 0.45。
     */
    public static final double COSINE_HIT_THRESHOLD = 0.45d;

    /** 与 MySQL 关键词路一致的摘要口径，保证同块双路命中能被预取去重。 */
    private static final int SNIPPET_CHARS = 260;

    private final MilvusKbChunkStore store;
    /** 可检索的文档集合（禁用知识库的文档被剔除）；null = 不做过滤（默认）。 */
    private final java.util.function.Supplier<java.util.Set<String>> enabledDocIds;

    public MilvusKbChunkRetriever(MilvusKbChunkStore store) {
        this(store, null);
    }

    public MilvusKbChunkRetriever(MilvusKbChunkStore store,
                                  java.util.function.Supplier<java.util.Set<String>> enabledDocIds) {
        this.store = store;
        this.enabledDocIds = enabledDocIds;
    }

    @Override
    public double lowScoreThreshold() {
        // 归一化后：0.45 余弦 → (1+0.45)/2 ≈ 0.725
        return (1d + COSINE_HIT_THRESHOLD) / 2d;
    }

    @Override
    public List<RetrievedChunk> search(String query, int topK, Duration budget) {
        try {
            List<MilvusKbChunkStore.KbHit> hits = store.search(query, topK,
                    Math.max(100, budget.toMillis()));
            java.util.Set<String> allowed = enabledDocIds == null ? null : enabledDocIds.get();
            var out = new ArrayList<RetrievedChunk>(hits.size());
            for (MilvusKbChunkStore.KbHit h : hits) {
                if (h.score() < lowScoreThreshold()) {
                    continue;
                }
                if (allowed != null && !allowed.contains(h.docId())) {
                    continue; // 文档所属知识库已禁用
                }
                out.add(new RetrievedChunk(h.docId(), h.title(), snippet(h.content()),
                        h.pageNo(), h.score()));
            }
            return out;
        } catch (Exception e) {
            // 无崩溃原则：检索失败返回空，回合按"无相关资料"降级
            return List.of();
        }
    }

    private static String snippet(String text) {
        String one = text.replaceAll("\\s+", " ").trim();
        return one.length() > SNIPPET_CHARS ? one.substring(0, SNIPPET_CHARS) + "…" : one;
    }
}
