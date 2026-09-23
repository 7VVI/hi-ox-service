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
        JsonSchemaBuilder.property(schema, "query", "string",
                "聚焦的搜索短语，2~16 字：只用用户消息中出现过的关键词组合，"
                        + "不要写完整问句，不要用 | 分隔多个关键词，"
                        + "不要自行添加用户未提到的产品名/型号/售后政策等词");
        return new ToolSpec("knowledge_search",
                "在知识库（产品手册/FAQ/售后政策）中检索证据。"
                        + "回答参数、政策类问题前应先调用本工具。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String userText = latestUserText(ctx);
        String query = sanitizeQuery(args.path("query").asText(""), userText);
        var retrievers = registry.all(Retriever.class, ctx.session().channel());
        if (retrievers.isEmpty() || query.isEmpty()) {
            return ToolResult.text("[knowledge_search] 知识检索服务未配置。请基于常识谨慎作答并说明资料有限。");
        }
        // 与证据预取、管理台检索测试共用同一混合检索入口（并行召回 + RRF/Rerank 融合）
        var top = fusion.search(query, retrievers, 4, Duration.ofMillis(1200));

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

    // ------------------------------------------------------- 检索词清洗（防臆测词稀释相关性）

    /**
     * 清洗模型给出的检索词：
     * <ol>
     *   <li>去掉装饰引号「」""''；</li>
     *   <li>按管道/顿号拆成多段（模型爱输出「a | b | c」串）；</li>
     *   <li>丢弃问句段（含 ？/?）；</li>
     *   <li>有用户原话基准时，丢弃与原话零交集的臆测段（如用户只说 clickhouse
     *       却出现的「产品型号」「SKU」「保修政策」）；全被过滤则保留首段兜底；</li>
     *   <li>限长 80 字符。</li>
     * </ol>
     * 剩余段以空格拼接为最终检索短语。
     */
    static String sanitizeQuery(String raw, String userText) {
        String q = raw == null ? "" : raw.trim()
                .replace("「", "").replace("」", "")
                .replace("\"", "").replace("'", "");
        if (q.isEmpty()) {
            return "";
        }
        String[] parts = q.split("\\s*[|｜、]\\s*");
        if (parts.length == 1) {
            // 单段：问句形态去掉问号即可
            return limit(q.replace("？", "").replace("?", "").trim());
        }
        var kept = new java.util.LinkedHashSet<String>();
        for (String p : parts) {
            String seg = p.trim();
            if (seg.isEmpty() || seg.contains("？") || seg.contains("?")) {
                continue; // 问句段丢弃
            }
            if (userText == null || userText.isEmpty() || relevant(seg, userText)) {
                kept.add(seg);
            }
        }
        if (kept.isEmpty()) {
            String first = parts[0].trim().replace("？", "").replace("?", "");
            return limit(first);
        }
        return limit(String.join(" ", kept));
    }

    /**
     * 段与用户原话的相关性：把段按 2 字滑窗切片段，**命中率过半**（≥60%）才算相关——
     * 单个二字命中太宽松（如「后台服务日志」仅靠「后台」），会把模型臆测的长段也放进来。
     */
    static boolean relevant(String seg, String userText) {
        String segLower = seg.toLowerCase();
        String textLower = userText.toLowerCase();
        if (textLower.contains(segLower)) {
            return true;
        }
        int n = segLower.length() - 1;
        if (n < 1) {
            return false;
        }
        int hit = 0;
        for (int i = 0; i < n; i++) {
            if (textLower.contains(segLower.substring(i, i + 2))) {
                hit++;
            }
        }
        return hit * 10 >= n * 6;
    }

    private static String limit(String s) {
        String v = s.trim();
        return v.length() > 80 ? v.substring(0, 80) : v;
    }

    /** 会话最近一轮的用户消息（本轮尚未入历史时为上一轮；无历史返回空串）。 */
    private static String latestUserText(ToolContext ctx) {
        try {
            var it = ctx.session().history().descendingIterator();
            if (it.hasNext()) {
                String preview = it.next().userPreview();
                return preview == null ? "" : preview;
            }
        } catch (Exception ignore) {
            // 会话状态不可用时退化为无基准（只做格式清洗）
        }
        return "";
    }
}
