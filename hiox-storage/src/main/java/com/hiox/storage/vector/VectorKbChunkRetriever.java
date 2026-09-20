package com.hiox.storage.vector;

import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.model.embed.EmbeddingClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * KB 分块检索器（向量存储 SPI 通用实现，Milvus/pgvector 共用）（知识库语义检索路）：
 * query 向量化 → kb_knowledge 向量检索 → 相似度阈值过滤。
 *
 * <p>支持按知识库向量模型分组：不同库配置了不同向量模型时，
 * 每个模型用其自身向量化 query 各搜一次再合并（向量空间必须一致才能可比）；
 * 全部库同模型时退化为单次默认检索。</p>
 *
 * <p>命中的分块以 {@link RetrievedChunk} 形式进入证据预取通道；
 * 与 MySQL FULLTEXT 关键词路互补，同块命中由预取步骤按 docId+snippet 去重。</p>
 */
public class VectorKbChunkRetriever implements com.hiox.agent.retrieve.Retriever {

    /**
     * 原始 COSINE 相似度命中阈值。KB 分块是长文本，语义相似度天然低于
     * FAQ 的"问对问"匹配（0.55），故放宽到 0.45。
     */
    public static final double COSINE_HIT_THRESHOLD = 0.45d;

    /** 与 MySQL 关键词路一致的摘要口径，保证同块双路命中能被预取去重。 */
    private static final int SNIPPET_CHARS = 260;

    private final VectorKbChunkStore store;
    /** 启用知识库的文档按向量模型分组（key="default"=未配置模型）；null = 不过滤。 */
    private final Supplier<Map<String, Set<String>>> docIdsByModel;
    /** 模型名 → 向量客户端；null 或返回 null = 用默认向量模型。 */
    private final Function<String, EmbeddingClient> clientFor;

    public VectorKbChunkRetriever(VectorKbChunkStore store) {
        this(store, null, null);
    }

    public VectorKbChunkRetriever(VectorKbChunkStore store,
                                  Supplier<Map<String, Set<String>>> docIdsByModel,
                                  Function<String, EmbeddingClient> clientFor) {
        this.store = store;
        this.docIdsByModel = docIdsByModel;
        this.clientFor = clientFor;
    }

    @Override
    public double lowScoreThreshold() {
        // 归一化后：0.45 余弦 → (1+0.45)/2 ≈ 0.725
        return (1d + COSINE_HIT_THRESHOLD) / 2d;
    }

    @Override
    public List<RetrievedChunk> search(String query, int topK, Duration budget) {
        try {
            long budgetMs = Math.max(100, budget.toMillis());
            Map<String, Set<String>> groups = docIdsByModel == null ? null : docIdsByModel.get();
            var merged = new ArrayList<RetrievedChunk>();
            if (groups == null || groups.isEmpty()) {
                merged.addAll(fit(store.search(query, topK, budgetMs, null), null));
            } else {
                for (Map.Entry<String, Set<String>> e : groups.entrySet()) {
                    EmbeddingClient client = clientFor == null ? null : clientFor.apply(e.getKey());
                    merged.addAll(fit(store.search(query, topK, budgetMs, client), e.getValue()));
                }
            }
            merged.sort((a, b) -> Double.compare(b.score(), a.score()));
            return merged.size() > topK ? merged.subList(0, topK) : merged;
        } catch (Exception e) {
            // 无崩溃原则：检索失败返回空，回合按"无相关资料"降级
            return List.of();
        }
    }

    /** 阈值 + 启用库过滤后的命中。 */
    private List<RetrievedChunk> fit(List<VectorKbChunkStore.KbHit> hits, Set<String> allowed) {
        var out = new ArrayList<RetrievedChunk>(hits.size());
        for (VectorKbChunkStore.KbHit h : hits) {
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
    }

    private static String snippet(String text) {
        String one = text.replaceAll("\\s+", " ").trim();
        return one.length() > SNIPPET_CHARS ? one.substring(0, SNIPPET_CHARS) + "…" : one;
    }
}