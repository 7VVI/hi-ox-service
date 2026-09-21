package com.hiox.agent.pipeline.steps;

import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessStep;
import com.hiox.agent.retrieve.HybridFusion;
import com.hiox.agent.retrieve.Retriever;
import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.model.rerank.RerankClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 证据预取：并行调用全部可用 Retriever（FAQ/Wiki/图谱/KB 向量/BM25），
 * 各路名次保留交给 {@link HybridFusion} 做 RRF 融合 + Rerank 精排后写入 ctx.evidence。
 * 单路弱命中不再直接成为证据——多路共识或重排判定相关才入选。
 *
 * <p>检索属旁路增强：任何失败都静默放行（证据缺失≠回合失败）。</p>
 */
public class EvidencePrefetchStep implements PreprocessStep {

    private static final Logger log = LoggerFactory.getLogger(EvidencePrefetchStep.class);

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
        String query = ctx.workingText();
        int k = Math.max(3, topN);

        var futures = retrievers.stream()
                .map(r -> CompletableFuture.supplyAsync(() -> r.search(query, k, budget))
                        .orTimeout(budget.toMillis() + 300, TimeUnit.MILLISECONDS)
                        .exceptionally(ex -> {
                            log.warn("[prefetch] retriever failed: {}", ex.toString());
                            return List.<RetrievedChunk>of();
                        }))
                .toList();

        var lanes = new ArrayList<List<RetrievedChunk>>(futures.size());
        for (CompletableFuture<List<RetrievedChunk>> f : futures) {
            try {
                lanes.add(f.get(budget.toMillis() + 500, TimeUnit.MILLISECONDS));
            } catch (TimeoutException | InterruptedException | java.util.concurrent.ExecutionException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                lanes.add(List.of());
                log.warn("[prefetch] lane timeout/error ignored: {}", e.toString());
            }
        }

        ctx.setEvidence(fusion.fuse(query, lanes, topN));
    }
}
