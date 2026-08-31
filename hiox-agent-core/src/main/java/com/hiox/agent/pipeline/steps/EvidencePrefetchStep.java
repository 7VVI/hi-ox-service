package com.hiox.agent.pipeline.steps;

import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessStep;
import com.hiox.agent.retrieve.Retriever;
import com.hiox.agent.retrieve.RetrievedChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 证据预取：并行调用全部可用 Retriever（向量/词法/产品目录等），
 * 归并去重后取 topN 写入 ctx.evidence，供上下文装配与澄清判定。
 *
 * 检索属旁路增强：任何失败都静默放行（证据缺失≠回合失败）。
 */
public class EvidencePrefetchStep implements PreprocessStep {

    private static final Logger log = LoggerFactory.getLogger(EvidencePrefetchStep.class);

    private final ExtensionRegistry registry;
    private final int topN;
    private final Duration budget;

    public EvidencePrefetchStep(ExtensionRegistry registry, int topN, Duration budget) {
        this.registry = registry;
        this.topN = topN;
        this.budget = budget;
    }

    public EvidencePrefetchStep(ExtensionRegistry registry) {
        this(registry, 5, Duration.ofMillis(1500));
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

        // docId+snippet 去重合并，score 归一化取最大值
        LinkedHashMap<String, RetrievedChunk> merged = new LinkedHashMap<>();
        for (CompletableFuture<List<RetrievedChunk>> f : futures) {
            try {
                f.get(budget.toMillis() + 500, TimeUnit.MILLISECONDS).forEach(c -> {
                    String key = c.docId() + "|" + Integer.toHexString(c.snippet().hashCode());
                    RetrievedChunk prev = merged.get(key);
                    if (prev == null || c.score() > prev.score()) {
                        merged.put(key, c);
                    }
                });
            } catch (TimeoutException | InterruptedException | java.util.concurrent.ExecutionException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                log.warn("[prefetch] merge timeout/error ignored: {}", e.toString());
            }
        }

        List<RetrievedChunk> top = new ArrayList<>(merged.values());
        top.sort(Comparator.comparingDouble(RetrievedChunk::score).reversed());
        if (top.size() > topN) {
            top = new ArrayList<>(top.subList(0, topN));
        }
        ctx.setEvidence(top);
    }
}
