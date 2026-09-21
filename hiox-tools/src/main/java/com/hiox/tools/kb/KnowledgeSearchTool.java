package com.hiox.tools.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.dto.Citation;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.retrieve.HybridFusion;
import com.hiox.agent.retrieve.Retriever;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * knowledge_search（R3）：跨全部注册检索器查知识库（RAG）。
 * 各路召回经 {@link HybridFusion}（RRF 融合 + Rerank 精排）后取 topN，
 * 证据块以 [E#] 编号喂给模型，同时产出 CitationListed 引用数据。
 */
@Capability(com.hiox.agent.tool.Tool.class)
public final class KnowledgeSearchTool implements AgentTool {

    private final ExtensionRegistry registry;
    private final HybridFusion fusion;

    public KnowledgeSearchTool(ExtensionRegistry registry) {
        this(registry, new HybridFusion(com.hiox.model.rerank.RerankClient.noop(), 60, 24, 0.30d, 0.45d));
    }

    public KnowledgeSearchTool(ExtensionRegistry registry, HybridFusion fusion) {
        this.registry = registry;
        this.fusion = fusion;
    }

    @Override
    public ToolSpec.Policy policy() {
        return ToolSpec.Policy.parallel(3000, 12, 4000);
    }

    @Override
    public ToolSpec spec() {
        var schema = JsonSchemaBuilder.object();
        JsonSchemaBuilder.required(schema, "query");
        JsonSchemaBuilder.property(schema, "query", "string", "完整检索问题");
        return new ToolSpec("knowledge_search",
                "在海鸥测绘知识库（产品手册/FAQ/售后政策）中检索证据。"
                        + "回答参数、政策类问题前应先调用本工具。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String query = args.path("query").asText("");
        var retrievers = registry.all(Retriever.class, ctx.session().channel());
        if (retrievers.isEmpty()) {
            return ToolResult.text("[knowledge_search] 知识检索服务未配置。请基于常识谨慎作答并说明资料有限。");
        }
        var lanes = new ArrayList<List<com.hiox.agent.retrieve.RetrievedChunk>>(retrievers.size());
        for (Retriever r : retrievers) {
            try {
                lanes.add(r.search(query, 5, Duration.ofMillis(1200)));
            } catch (RuntimeException e) {
                lanes.add(List.of()); // 单个检索器失败不阻断
            }
        }
        var top = fusion.fuse(query, lanes, 4);

        double best = top.isEmpty() ? 0 : top.get(0).score();
        if (top.isEmpty() || best < fusion.minEvidenceScore()) {
            return ToolResult.text("[knowledge_search] 未找到有效证据（最高相关度 "
                    + String.format("%.2f", best) + "）。如无把握请如实告知用户并建议转人工。");
        }
        var citations = new ArrayList<Citation>();
        var obs = new StringBuilder("[knowledge_search] 找到 ").append(top.size())
                .append(" 条证据：\n");
        for (int i = 0; i < top.size(); i++) {
            var c = top.get(i);
            obs.append("[E").append(i + 1).append("] 《").append(c.title())
                    .append("》").append(c.pageNo() == null ? "" : "(P" + c.pageNo() + ")")
                    .append(": ").append(c.snippet()).append('\n');
            citations.add(new Citation(i + 1, c.docId(), c.title(), c.pageNo(), c.snippet()));
        }
        return ToolResult.cited(obs.toString(), citations);
    }
}
