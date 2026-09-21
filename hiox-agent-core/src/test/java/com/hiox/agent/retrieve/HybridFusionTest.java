package com.hiox.agent.retrieve;

import com.hiox.model.rerank.RerankClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 融合内核：RRF 名次免疫分数口径、重排权威过滤、单路强分救援与失败降级。 */
class HybridFusionTest {

    private static RetrievedChunk c(String docId, String title, double score) {
        return new RetrievedChunk(docId, title, title + " 的正文片段", null, score);
    }

    /** 朴素 RerankClient 桩：按给定 docs→分数映射打分。 */
    private static RerankClient stubRerank(java.util.function.BiFunction<String, List<String>, double[]> fn) {
        return new RerankClient() {
            @Override
            public double[] rerank(String query, List<String> docs) {
                return fn.apply(query, docs);
            }
        };
    }

    @Test
    void rrfPrefersMultiLaneConsensusOverSingleLaneInflatedScore() {
        // 词法路第一名 raw=1.0（旧口径下会压过一切）；语义路/FAQ 路共识指向 doc-b
        var kwLane = List.of(c("doc-a", "词法第一", 1.0), c("doc-b", "共识块", 0.4));
        var vecLane = List.of(c("doc-b", "共识块", 0.9), c("doc-a", "词法第一", 0.5));
        var faqLane = List.of(c("doc-b", "共识块", 0.8));
        var fusion = new HybridFusion(RerankClient.noop(), 60, 24, 0.30d, 0.45d);
        var out = fusion.fuse("q", List.of(kwLane, vecLane, faqLane), 5);
        assertFalse(out.isEmpty());
        assertEquals("doc-b", out.get(0).docId());
    }

    @Test
    void weakSingleLaneHitIsFilteredInRrfMode() {
        // 只在一路排第三的弱命中：归一分 <0.30 且 raw<0.75 → 不入选
        var lane1 = List.of(c("x1", "强命中", 0.9));
        var lane2 = List.of(c("x2", "弱命中", 0.5), c("x3", "弱命中2", 0.45), c("w1", "垫底", 0.35));
        var fusion = new HybridFusion(RerankClient.noop(), 60, 24, 0.30d, 0.45d);
        var out = fusion.fuse("q", List.of(lane1, lane2), 5);
        assertTrue(out.stream().noneMatch(r -> r.docId().equals("w1")));
    }

    @Test
    void consensusWithLowRawScoreIsDropped() {
        // 两路共识但各路原始分都低于下限（0.45）→ 相关分不足，不入选；
        // 单路强分 0.8 仍走救援保留
        var lane1 = List.of(c("strong", "强直击", 0.8), c("weak-c", "弱共识", 0.40));
        var lane2 = List.of(c("weak-c", "弱共识", 0.42));
        var fusion = new HybridFusion(RerankClient.noop(), 60, 24, 0.30d, 0.45d);
        var out = fusion.fuse("q", List.of(lane1, lane2), 5);
        assertTrue(out.stream().noneMatch(r -> r.docId().equals("weak-c")));
        assertEquals("strong", out.get(0).docId());
    }

    @Test
    void consensusAtOrAboveRawScoreFloorIsKept() {
        // 两路共识且原始分达到下限（0.46 ≥ 0.45）→ 正常入选
        var lane1 = List.of(c("keep", "达标共识", 0.46));
        var lane2 = List.of(c("keep", "达标共识", 0.50));
        var fusion = new HybridFusion(RerankClient.noop(), 60, 24, 0.30d, 0.45d);
        var out = fusion.fuse("q", List.of(lane1, lane2), 5);
        assertEquals(1, out.size());
        assertEquals("keep", out.get(0).docId());
    }

    @Test
    void rerankCliffTrimsWeakTail() {
        // 重排分断崖：0.9 → 0.85 平缓，0.85 → 0.30 相对跌 65%（>35% 断崖）→ 尾部丢弃
        var lane1 = List.of(c("a", "A", 0.9), c("b", "B", 0.85), c("tail", "断崖尾巴", 0.3));
        var lane2 = List.of(c("a", "A", 0.88), c("b", "B", 0.86), c("tail", "断崖尾巴", 0.2));
        RerankClient rerank = stubRerank((q, docs) -> {
            double[] scores = new double[docs.size()];
            for (int i = 0; i < docs.size(); i++) {
                scores[i] = docs.get(i).startsWith("A") ? 0.90
                        : docs.get(i).startsWith("B") ? 0.85 : 0.30;
            }
            return scores;
        });
        var fusion = new HybridFusion(rerank, 60, 24, 0.30d, 0.45d);
        var out = fusion.fuse("q", List.of(lane1, lane2), 5);
        assertEquals(2, out.size());
        assertTrue(out.stream().noneMatch(r -> r.docId().equals("tail")));
    }

    @Test
    void singleStrongLaneHitIsRescued() {
        // 仅 FAQ 一路命中但相似度极高（raw 0.85）→ 救援保留，且分数取 raw 口径
        var faqLane = List.of(c("faq-1", "直击问答", 0.85));
        var fusion = new HybridFusion(RerankClient.noop(), 60, 24, 0.30d, 0.45d);
        var out = fusion.fuse("q", List.of(faqLane, List.of(), List.of()), 5);
        assertEquals(1, out.size());
        assertEquals("faq-1", out.get(0).docId());
        assertEquals(0.85, out.get(0).score(), 1e-9);
    }

    @Test
    void rerankOverridesFusedOrderAndFiltersIrrelevant() {
        // RRF 把 doc-a 排前面，但重排判定 doc-b 相关、doc-a 不相关
        var lane1 = List.of(c("doc-a", "RRF 冠军", 0.9));
        var lane2 = List.of(c("doc-b", "重排冠军", 0.8), c("doc-a", "RRF 冠军", 0.4));
        RerankClient rerank = stubRerank((q, docs) -> new double[]{
                docs.get(0).startsWith("RRF 冠军") ? 0.10 : 0.72,
                docs.get(1).startsWith("RRF 冠军") ? 0.10 : 0.72});
        var fusion = new HybridFusion(rerank, 60, 24, 0.30d, 0.45d);
        assertTrue(fusion.rerankConfigured());
        var out = fusion.fuse("q", List.of(lane1, lane2), 5);
        assertEquals(1, out.size());
        assertEquals("doc-b", out.get(0).docId());
        assertEquals(0.72, out.get(0).score(), 1e-9);
    }

    @Test
    void rerankFailureFallsBackToRrfOrder() {
        RerankClient broken = stubRerank((q, docs) -> {
            throw new IllegalStateException("rerank 服务不可用");
        });
        var lane1 = List.of(c("doc-a", "共识", 0.9), c("doc-b", "次名", 0.6));
        var lane2 = List.of(c("doc-a", "共识", 0.7));
        var fusion = new HybridFusion(broken, 60, 24, 0.30d, 0.45d);
        assertTrue(fusion.rerankConfigured());
        var out = fusion.fuse("q", List.of(lane1, lane2), 5);
        assertEquals("doc-a", out.get(0).docId());
    }

    @Test
    void rerankSkippedWhenFewerThanTwoCandidates() {
        RerankClient rerank = stubRerank((q, docs) -> { throw new IllegalStateException("不应调用"); });
        var fusion = new HybridFusion(rerank, 60, 24, 0.30d, 0.45d);
        var out = fusion.fuse("q", List.of(List.of(c("only", "唯一", 0.9))), 5);
        assertEquals(1, out.size());
    }

    @Test
    void topNCapsOutput() {
        var lanes = List.of(
                List.of(c("a", "a", 0.9), c("b", "b", 0.85), c("c", "c", 0.8),
                        c("d", "d", 0.75), c("e", "e", 0.7), c("f", "f", 0.65)));
        var fusion = new HybridFusion(RerankClient.noop(), 60, 24, 0.30d, 0.45d);
        assertEquals(2, fusion.fuse("q", lanes, 2).size());
    }

    @Test
    void emptyLanesYieldEmptyEvidence() {
        var fusion = new HybridFusion(RerankClient.noop(), 60, 24, 0.30d, 0.45d);
        assertTrue(fusion.fuse("q", List.of(List.of(), List.of()), 5).isEmpty());
        assertTrue(fusion.fuse("q", List.of(), 5).isEmpty());
    }
}
