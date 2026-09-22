package com.hiox.agent.retrieve;

import com.hiox.model.rerank.RerankClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 混合检索融合器：多路召回（每路一个已排序列表）→ <b>RRF 倒数排名融合</b> →
 * <b>Rerank 精排</b>（配置了重排模型时）。取代"各路结果按分数取最大直接合并"的旧口径——
 * 各路分数分布不同（向量余弦 / BM25 校准分），直接比大小会让某一路的虚高分
 * 挤掉真正相关的语义命中；RRF 只看名次，天然免疫分数口径差异。
 *
 * <p>证据入选与分数口径：</p>
 * <ul>
 *   <li>重排模式（configured=true）：候选池（RRF 前 rerankCandidates）交重排模型打相关分，
 *       低于 rerankThreshold 视为"片段与问题不相关"直接丢弃——相关性由模型权威判定；
*    </li>
 *   <li>RRF 模式（未配置重排，降级）：只保留「<b>≥2 路共识</b>命中」或「单路强分
 *       （raw≥{@value #SINGLE_LANE_RESCUE}，如 FAQ 高相似直击）」，单路弱命中不再直接
 *       成为证据。证据分 = 归一 RRF（min(1, rrf×(k+1)/路数)，全路第一名≈1.0），
 *       救援命中取该路原始分。</li>
 * </ul>
 *
 * <p>任何失败（重排超时/异常）都回退 RRF 规则，绝不抛出——证据缺失允许降级（无崩溃原则）。</p>
 */
public final class HybridFusion {

    private static final Logger log = LoggerFactory.getLogger(HybridFusion.class);

    /** 单路强分救援线：raw 分数达到此值视为该路强直击（各路入参已过自身阈值）。 */
    public static final double SINGLE_LANE_RESCUE = 0.75d;

    /** RRF 模式归一分的入选线（共识命中的分数下限，供 no-evidence 判定对齐）。 */
    public static final double FUSED_MIN_SCORE = 0.30d;

    /**
     * 质量断崖衰减系数（0~1）：证据按分数降序排列后，若某条分数比前一条低超过
     * 该比例（如 0.9 → &lt;0.585），视为相关性断崖，从这条起全部丢弃——
     * 证据数量由检索质量决定，而不是硬凑满 topN。
     */
    public static final double QUALITY_CLIFF_DECAY = 0.35d;

    private final RerankClient rerankClient;
    private final int fusionK;
    private final int rerankCandidates;
    private final double rerankThreshold;
    /** 证据相关分下限：RRF 模式下共识命中的各路原始分低于此值也丢弃（可配置）。 */
    private final double minRawScore;

    public HybridFusion(RerankClient rerankClient, int fusionK, int rerankCandidates,
                        double rerankThreshold, double minRawScore) {
        this.rerankClient = rerankClient == null ? RerankClient.noop() : rerankClient;
        this.fusionK = Math.max(1, fusionK);
        this.rerankCandidates = Math.max(1, rerankCandidates);
        this.rerankThreshold = rerankThreshold;
        this.minRawScore = Math.min(Math.max(0d, minRawScore), SINGLE_LANE_RESCUE);
    }

    /**
     * 统一混合检索入口（EvidencePrefetch / knowledge_search 工具 / 管理台检索测试共用）：
     * 并行调用全部检索器（单路超时隔离，失败/超时返回空路）→ RRF+Rerank 融合。
     * 任何一路的故障或慢查询都不拖累其它路与总时延（无崩溃原则）。
     *
     * @param query      已消解指代的完整问题
     * @param retrievers 全部可用检索器（允许空列表）
     * @param topK       最终证据条数上限
     * @param budget     单路检索时间预算
     */
    public List<RetrievedChunk> search(String query, List<Retriever> retrievers,
                                       int topK, Duration budget) {
        if (retrievers == null || retrievers.isEmpty()) {
            return List.of();
        }
        long budgetMs = Math.max(100, budget.toMillis());
        int k = Math.max(3, topK);
        var futures = retrievers.stream()
                .map(r -> CompletableFuture.supplyAsync(() -> r.search(query, k, budget))
                        .orTimeout(budgetMs + 300, TimeUnit.MILLISECONDS)
                        .exceptionally(ex -> {
                            log.warn("[fusion] retriever failed: {}", ex.toString());
                            return List.<RetrievedChunk>of();
                        }))
                .toList();
        var lanes = new ArrayList<List<RetrievedChunk>>(futures.size());
        for (CompletableFuture<List<RetrievedChunk>> f : futures) {
            try {
                lanes.add(f.get(budgetMs + 500, TimeUnit.MILLISECONDS));
            } catch (TimeoutException | InterruptedException | java.util.concurrent.ExecutionException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                lanes.add(List.of());
                log.warn("[fusion] lane timeout/error ignored: {}", e.toString());
            }
        }
        return fuse(query, lanes, topK);
    }

    /**
     * 融合多路召回结果。
     *
     * @param query 已消解指代的完整问题（重排用）
     * @param lanes 各路检索结果（每路内部应已按分数降序；允许空列表）
     * @param topN  最终证据条数上限
     */
    public List<RetrievedChunk> fuse(String query, List<List<RetrievedChunk>> lanes, int topN) {
        if (topN <= 0 || lanes == null || lanes.isEmpty()) {
            return List.of();
        }
        // 1. RRF 融合：只按名次计分，key=docId|snippetHash 跨路去重
        record Cand(RetrievedChunk chunk, double rrf, double raw, int lanes) {}
        var fused = new LinkedHashMap<String, Cand>();
        int activeLanes = 0;
        for (List<RetrievedChunk> lane : lanes) {
            if (lane == null || lane.isEmpty()) {
                continue;
            }
            activeLanes++;
            for (int r = 0; r < lane.size(); r++) {
                RetrievedChunk c = lane.get(r);
                String key = key(c);
                double contrib = 1d / (fusionK + r);
                Cand prev = fused.get(key);
                if (prev == null) {
                    fused.put(key, new Cand(c, contrib, c.score(), 1));
                } else {
                    fused.put(key, new Cand(prev.chunk(), prev.rrf() + contrib,
                            Math.max(prev.raw(), c.score()), prev.lanes() + 1));
                }
            }
        }
        if (fused.isEmpty()) {
            return List.of();
        }
        var ranked = new ArrayList<>(fused.values());
        ranked.sort((a, b) -> Double.compare(b.rrf(), a.rrf()));
        if (ranked.size() > rerankCandidates) {
            ranked = new ArrayList<>(ranked.subList(0, rerankCandidates));
        }

        // 2. Rerank 精排（未配置或候选不足 2 条时跳过）
        if (rerankClient.configured() && ranked.size() >= 2) {
            try {
                var texts = ranked.stream()
                        .map(c -> c.chunk().title() + "\n" + c.chunk().snippet())
                        .toList();
                double[] scores = rerankClient.rerank(query, texts);
                var out = new ArrayList<RetrievedChunk>(topN);
                for (int i = 0; i < scores.length && out.size() < topN; i++) {
                    if (scores[i] >= rerankThreshold) {
                        RetrievedChunk c = ranked.get(i).chunk();
                        out.add(new RetrievedChunk(c.docId(), c.title(), c.snippet(),
                                c.pageNo(), round(scores[i])));
                    }
                }
                log.debug("[fusion] rerank 保留 {}/{} 候选（阈值 {}）", out.size(), ranked.size(),
                        rerankThreshold);
                return qualityTrim(out);
            } catch (Exception e) {
                log.warn("[fusion] rerank 失败，回退 RRF 规则: {}", e.toString());
            }
        }

        // 3. RRF 模式：≥2 路共识 或 单路强分救援；共识命中同时要求各路原始分达下限
        double scale = (double) (fusionK + 1) / Math.max(1, activeLanes);
        var out = new ArrayList<RetrievedChunk>(topN);
        for (Cand c : ranked) {
            if (out.size() >= topN) {
                break;
            }
            double norm = Math.min(1d, c.rrf() * scale);
            if (c.lanes() >= 2 && c.raw() >= minRawScore) {
                out.add(new RetrievedChunk(c.chunk().docId(), c.chunk().title(),
                        c.chunk().snippet(), c.chunk().pageNo(),
                        round(norm >= FUSED_MIN_SCORE ? norm : FUSED_MIN_SCORE)));
            } else if (c.raw() >= SINGLE_LANE_RESCUE) {
                // 救援命中直接采信该路原始强分（归一分体现不出单路直击的把握度）
                out.add(new RetrievedChunk(c.chunk().docId(), c.chunk().title(),
                        c.chunk().snippet(), c.chunk().pageNo(), round(c.raw())));
            }
        }
        return qualityTrim(out);
    }

    /** 重排是否可用（决定 no-evidence 判定采用哪套分数口径）。 */
    public boolean rerankConfigured() {
        return rerankClient.configured();
    }

    /**
     * 质量断崖截断：按分数降序检查相邻两条，若某条分数比前一条低超过
     * {@link #QUALITY_CLIFF_DECAY} 比例，视为相关性断崖，从这条起全部丢弃。
     * 首条永远保留（已过入选规则），证据数量随检索质量伸缩。
     */
    private static List<RetrievedChunk> qualityTrim(List<RetrievedChunk> out) {
        if (out.size() <= 1) {
            return out;
        }
        var sorted = new ArrayList<>(out);
        sorted.sort((a, b) -> Double.compare(b.score(), a.score()));
        var trimmed = new ArrayList<RetrievedChunk>(sorted.size());
        trimmed.add(sorted.get(0));
        for (int i = 1; i < sorted.size(); i++) {
            RetrievedChunk prev = trimmed.get(trimmed.size() - 1);
            if (sorted.get(i).score() < prev.score() * (1d - QUALITY_CLIFF_DECAY)) {
                break; // 断崖：后面只会更弱，全部丢弃
            }
            trimmed.add(sorted.get(i));
        }
        return trimmed;
    }

    /** 证据最低有效分（与 fuse 输出的分数同口径）：工具路与澄清判定共用。 */
    public double minEvidenceScore() {
        return rerankConfigured() ? rerankThreshold : FUSED_MIN_SCORE;
    }

    /** 与 EvidencePrefetchStep 一致的跨路去重键。 */
    public static String key(RetrievedChunk c) {
        return c.docId() + "|" + Integer.toHexString(c.snippet().hashCode());
    }

    private static double round(double v) {
        return Math.round(v * 1000d) / 1000d;
    }
}
