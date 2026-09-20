package com.hiox.storage.vector;

import com.hiox.agent.retrieve.RetrievedChunk;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * FAQ 检索器（向量存储 SPI 通用实现，Milvus/pgvector 共用）：
 * query 向量化 → faq_knowledge 全分区向量检索 → 相似度阈值过滤。
 *
 * <p>命中的问答对以 {@link RetrievedChunk} 形式进入证据预取通道
 * （title=问题，snippet=答案，docId=来源文档），模型据此回答售后/故障类问题。</p>
 */
public class VectorFaqRetriever implements com.hiox.agent.retrieve.Retriever {

    /** 原始 COSINE 相似度命中阈值（设计文档 §2.2：≥0.55 视为命中）。 */
    public static final double COSINE_HIT_THRESHOLD = 0.55d;

    private final VectorFaqStore store;

    public VectorFaqRetriever(VectorFaqStore store) {
        this.store = store;
    }

    @Override
    public double lowScoreThreshold() {
        // 归一化后：0.55 余弦 → (1+0.55)/2 ≈ 0.775
        return (1d + COSINE_HIT_THRESHOLD) / 2d;
    }

    @Override
    public List<RetrievedChunk> search(String query, int topK, Duration budget) {
        try {
            List<VectorFaqStore.FaqHit> hits = store.search(query, topK,
                    Math.max(100, budget.toMillis()));
            var out = new ArrayList<RetrievedChunk>(hits.size());
            for (VectorFaqStore.FaqHit h : hits) {
                if (h.score() < lowScoreThreshold()) {
                    continue;
                }
                out.add(new RetrievedChunk(h.source(), h.question(), h.answer(), null, h.score()));
            }
            return out;
        } catch (Exception e) {
            // 无崩溃原则：检索失败返回空，回合按"无相关资料"降级
            return List.of();
        }
    }
}