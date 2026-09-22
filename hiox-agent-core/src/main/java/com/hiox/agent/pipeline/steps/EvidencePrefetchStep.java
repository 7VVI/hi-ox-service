package com.hiox.agent.pipeline.steps;

import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessStep;
import com.hiox.agent.retrieve.HybridFusion;
import com.hiox.agent.retrieve.Retriever;
import com.hiox.model.rerank.RerankClient;

import java.time.Duration;
import java.util.List;

/**
 * 证据预取：并行调用全部可用 Retriever（FAQ/Wiki/图谱/KB 向量/BM25），
 * 经 {@link HybridFusion#search}（与 knowledge_search 工具、管理台检索测试共用的
 * 同一混合检索入口）做 RRF 融合 + Rerank 精排后写入 ctx.evidence。
 * 单路弱命中不再直接成为证据——多路共识或重排判定相关才入选。
 *
 * <p>检索属旁路增强：任何失败都静默放行（证据缺失≠回合失败）。</p>
 */
public class EvidencePrefetchStep implements PreprocessStep {

    private final ExtensionRegistry registry;
    private final int topN;
    private final Duration budget;
    private final HybridFusion fusion;

    public EvidencePrefetchStep(ExtensionRegistry registry, int topN, Duration budget) {
        this(registry, topN, budget, new HybridFusion(RerankClient.noop(), 60, 24, 0.30d, 0.45d));
    }

    public EvidencePrefetchStep(ExtensionRegistry registry, int topN, Duration budget,
                                HybridFusion fusion) {
        this.registry = registry;
        this.topN = topN;
        this.budget = budget;
        this.fusion = fusion == null ? new HybridFusion(RerankClient.noop(), 60, 24, 0.30d, 0.45d) : fusion;
    }

    @Override
    public String name() {
        return "evidence-prefetch";
    }

    @Override
    public int order() {
        return 50;
    }

    @Override
    public void apply(PreprocessContext ctx) {
        List<Retriever> retrievers = registry.all(Retriever.class, ctx.session.channel());
        if (retrievers.isEmpty()) {
            return;
        }
        ctx.setEvidence(fusion.search(ctx.workingText(), retrievers, topN, budget));
    }
}
