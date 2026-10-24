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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * knowledge_search（R3）：跨全部注册检索器查知识库（RAG）。
 * 各路召回经 {@link HybridFusion}（RRF 融合 + Rerank 精排）后取 topN，
 * 证据块以 [E#] 编号喂给模型，同时产出 CitationListed 引用数据。
 *
 * <p>会话级检索词去重（词段粒度）：清洗后的关键词按段归一化登记，
 * 新调用只检索「本会话还没查过的段」；全部段都重复时<b>自动改写</b>——
 * 从用户原话提取尚未覆盖的关键词重组新检索词继续查（不让模型空跑一轮），
 * 用户原话也已全覆盖才返回"结果已在上下文"。确保不重复检索且尽量全面。</p>
 */
@Capability(com.hiox.agent.tool.Tool.class)
public final class KnowledgeSearchTool implements AgentTool {

    /** 每会话保留的最近检索词段数（超出淘汰最旧）。 */
    private static final int PER_SESSION_SEGMENTS = 24;
    /** 去重缓存覆盖的会话数上限（防长驻进程内存膨胀，超限整体清理）。 */
    private static final int MAX_TRACKED_SESSIONS = 512;

    private final ExtensionRegistry registry;
    private final HybridFusion fusion;
    /** 会话 → 已检索词段（归一化）集合；工具为 registry 单例，Map 随实例存活。 */
    private final Map<String, LinkedHashSet<String>> searchedSegments = new ConcurrentHashMap<>();
    /**
     * 会话 → 检索结果缓存（归一化首段 → 观测文本）：同一关键词重复调用时
     * 直接返回上次证据（零检索成本），不依赖模型"基于已有证据作答"的自觉——
     * 证据若被上下文压缩掉，模型也能拿到内容。
     */
    private final Map<String, LinkedHashMap<String, CachedResult>> resultCache = new ConcurrentHashMap<>();

    /** 缓存的一次检索产物（观测文本 + 引用）。 */
    private record CachedResult(String observation, List<Citation> citations) {
    }

    /** 每会话缓存条数上限（防膨胀）。 */
    private static final int PER_SESSION_CACHE = 6;

    public KnowledgeSearchTool(ExtensionRegistry registry) {
        this(registry, new HybridFusion(com.hiox.model.rerank.RerankClient.noop(), 60, 24, 0.30d, 0.45d));
    }

    public KnowledgeSearchTool(ExtensionRegistry registry, HybridFusion fusion) {
        this.registry = registry;
        this.fusion = fusion;
    }

    /**
     * 词段级去重（主题覆盖判定）：返回入参段中「本会话尚未覆盖」的子列表，
     * 并把全部段登记进会话记录（淘汰超限旧段）。
     * 覆盖 = 精确命中 / 互为子串 / 公共前缀≥3字且≥较短段40% / 2-gram重叠≥60%
     * ——拦住「无人船电池」已查后模型又发「无人船电池提示词」「无人船提示词」这类主题变体。
     */
    private List<String> takeNewSegments(String sessionId, List<String> normalizedSegments) {
        if (sessionId.isEmpty() || normalizedSegments.isEmpty()) {
            return new ArrayList<>(normalizedSegments);
        }
        synchronized (searchedSegments) {
            LinkedHashSet<String> set = searchedSegments.computeIfAbsent(sessionId, k -> new LinkedHashSet<>());
            var fresh = new ArrayList<String>();
            for (String seg : normalizedSegments) {
                if (!segmentCovered(seg, set)) {
                    fresh.add(seg);
                }
            }
            set.addAll(normalizedSegments);
            while (set.size() > PER_SESSION_SEGMENTS) {
                Iterator<String> it = set.iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
            if (searchedSegments.size() > MAX_TRACKED_SESSIONS) {
                int toDrop = searchedSegments.size() / 2;
                Iterator<String> it = searchedSegments.keySet().iterator();
                for (int i = 0; i < toDrop && it.hasNext(); i++) {
                    it.next();
                    it.remove();
                }
            }
            return fresh;
        }
    }

    /** 本会话已检索词段集合快照（改写判定用）。 */
    private LinkedHashSet<String> searchedSet(String sessionId) {
        synchronized (searchedSegments) {
            LinkedHashSet<String> set = searchedSegments.get(sessionId);
            return set == null ? new LinkedHashSet<>() : new LinkedHashSet<>(set);
        }
    }

    /**
     * 主题覆盖判定：新段是否已被已检索段集合覆盖。任一命中即覆盖——
     * <ul>
     *   <li>精确相等或互为子串（「无人船电池提示词」含已查的「无人船电池」）；</li>
     *   <li>公共前缀 ≥3 字且 ≥ 较短段长 40%（「无人船提示词」与「无人船电池」共享前缀「无人船」）；</li>
     *   <li>2-gram 重叠率 ≥60%（同词序打乱的重叠变体）。</li>
     * </ul>
     */
    static boolean segmentCovered(String seg, java.util.Collection<String> searched) {
        if (seg == null || seg.isEmpty() || searched == null || searched.isEmpty()) {
            return false;
        }
        String s = seg.toLowerCase();
        for (String raw : searched) {
            String t = raw == null ? "" : raw.toLowerCase();
            if (t.isEmpty() || t.equals(s) || s.contains(t) || t.contains(s)) {
                return true;
            }
            int prefix = 0;
            int max = Math.min(s.length(), t.length());
            while (prefix < max && s.charAt(prefix) == t.charAt(prefix)) {
                prefix++;
            }
            if (prefix >= 3 && prefix * 10 >= Math.min(s.length(), t.length()) * 4) {
                return true;
            }
            if (gramOverlap(s, t) >= 60) {
                return true;
            }
        }
        return false;
    }

    /** 两串的 2-gram 重叠率（0~100，按 s 的 gram 命中 t 计）。 */
    private static int gramOverlap(String s, String t) {
        int n = s.length() - 1;
        if (n < 1) {
            return 0;
        }
        int hit = 0;
        for (int i = 0; i < n; i++) {
            if (t.contains(s.substring(i, i + 2))) {
                hit++;
            }
        }
        return hit * 100 / n;
    }

    /** 去重归一化：小写 + 去全部空白（大小写/空格差异视为同一关键词）。 */
    static String normalizeForDedup(String query) {
        return query == null ? "" : query.toLowerCase().replaceAll("\\s+", "");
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
        // 相关性过滤/改写一律以「当前轮用户问题」为基准（history 里是旧轮次，会误判）
        String userText = ctx.currentQuery().isBlank() ? latestUserText(ctx) : ctx.currentQuery();
        String sid = ctx.sessionId() == null ? "" : ctx.sessionId();
        List<String> segments = sanitizeSegments(args.path("query").asText(""), userText);
        var retrievers = registry.all(Retriever.class, ctx.session().channel());
        if (retrievers.isEmpty() || segments.isEmpty()) {
            return ToolResult.text("[knowledge_search] 知识检索服务未配置。请基于常识谨慎作答并说明资料有限。");
        }
        // 词段级去重：只检索本会话尚未覆盖的段；登记后重组检索短语
        List<String> fresh = takeNewSegments(sid,
                segments.stream().map(KnowledgeSearchTool::normalizeForDedup).toList());
        String query;
        String note;
        if (!fresh.isEmpty()) {
            // 新段非空：用「新段对应的原始形态」重组（保持原始大小写供展示）
            query = String.join(" ", pickOriginal(segments, fresh));
            note = segments.size() > fresh.size()
                    ? "[knowledge_search] 已跳过本会话检索过的重复关键词，本次检索：" + query + "\n"
                    : "";
        } else {
            // 全部段重复（代码层约束，不依赖模型判断）：
            // 1) 命中结果缓存 → 直接返回上次证据（零检索成本，上下文被压缩也能拿到）
            String firstKey = normalizeForDedup(segments.get(0));
            CachedResult cached = takeCached(sid, firstKey);
            if (cached != null) {
                return ToolResult.cited("[knowledge_search] 关键词「" + String.join(" ", segments)
                        + "」本会话刚已检索过，未重复检索；以下为该次检索的证据（直接使用）：\n"
                        + cached.observation(), cached.citations());
            }
            // 2) 无缓存 → 自动改写为用户原话中未覆盖的关键词继续查
            String alt = deriveAlternativeQuery(userText, searchedSet(sid));
            if (alt.isEmpty()) {
                return ToolResult.text("[knowledge_search] 关键词「" + String.join(" ", segments)
                        + "」及其覆盖的用户问题范围本会话均已检索，结果已在你的上下文中。"
                        + "请直接基于已有证据作答；不要再检索相同内容。");
            }
            query = alt;
            note = "[knowledge_search] 关键词「" + String.join(" ", segments)
                    + "」刚已检索过，已自动改写为新关键词：" + alt + "\n";
            // 改写词也要登记，防下一轮又拿它重复检索
            takeNewSegments(sid, List.of(normalizeForDedup(alt)));
        }
        // 与证据预取、管理台检索测试共用同一混合检索入口（并行召回 + RRF/Rerank 融合）
        var top = fusion.search(query, retrievers, 4, Duration.ofMillis(1200));

        double best = top.isEmpty() ? 0 : top.get(0).score();
        if (top.isEmpty() || best < fusion.minEvidenceScore()) {
            return ToolResult.text(note + "[knowledge_search] 未找到有效证据（最高相关度 "
                    + String.format("%.2f", best) + "）。如无把握请如实告知用户并建议转人工。");
        }
        var citations = new ArrayList<Citation>();
        var obs = new StringBuilder(note).append("[knowledge_search] 找到 ").append(top.size())
                .append(" 条证据：\n");
        for (int i = 0; i < top.size(); i++) {
            var c = top.get(i);
            obs.append("[E").append(i + 1).append("] 《").append(c.title())
                    .append("》").append(c.pageNo() == null ? "" : "(P" + c.pageNo() + ")")
                    .append(": ").append(c.snippet()).append('\n');
            citations.add(new Citation(i + 1, c.docId(), c.title(), c.pageNo(), c.snippet()));
        }
        // 有实质证据的结果进缓存：同关键词再来（模型重复调用/上下文被压缩）直接复用
        putCached(sid, normalizeForDedup(query), new CachedResult(
                "[knowledge_search] 找到 " + top.size() + " 条证据：\n" + evidenceBody(top), citations));
        return ToolResult.cited(obs.toString(), citations);
    }

    /** 证据列表正文（缓存复用时的统一形态，去掉一次性 note 前缀）。 */
    private static String evidenceBody(List<com.hiox.agent.retrieve.RetrievedChunk> top) {
        var sb = new StringBuilder();
        for (int i = 0; i < top.size(); i++) {
            var c = top.get(i);
            sb.append("[E").append(i + 1).append("] 《").append(c.title())
                    .append("》").append(c.pageNo() == null ? "" : "(P" + c.pageNo() + ")")
                    .append(": ").append(c.snippet()).append('\n');
        }
        return sb.toString();
    }

    /** 取缓存：精确命中优先；否则任一缓存键与请求键主题互覆（子串/前缀/gram）即命中。 */
    private CachedResult takeCached(String sessionId, String key) {
        if (sessionId.isEmpty() || key.isEmpty()) {
            return null;
        }
        synchronized (resultCache) {
            LinkedHashMap<String, CachedResult> map = resultCache.get(sessionId);
            if (map == null) {
                return null;
            }
            CachedResult exact = map.get(key);
            if (exact != null) {
                return exact;
            }
            for (var e : map.entrySet()) {
                if (segmentCovered(key, List.of(e.getKey()))) {
                    return e.getValue();
                }
            }
            return null;
        }
    }

    private void putCached(String sessionId, String key, CachedResult result) {
        if (sessionId.isEmpty() || key.isEmpty()) {
            return;
        }
        synchronized (resultCache) {
            LinkedHashMap<String, CachedResult> map = resultCache
                    .computeIfAbsent(sessionId, k -> new LinkedHashMap<>());
            map.put(key, result);
            while (map.size() > PER_SESSION_CACHE) {
                Iterator<String> it = map.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
            if (resultCache.size() > MAX_TRACKED_SESSIONS) {
                int toDrop = resultCache.size() / 2;
                Iterator<String> it = resultCache.keySet().iterator();
                for (int i = 0; i < toDrop && it.hasNext(); i++) {
                    it.next();
                    it.remove();
                }
            }
        }
    }

    /** 从原始段列表中挑出（归一化后）属于新段的原始形态，保持顺序。 */
    private static List<String> pickOriginal(List<String> segments, List<String> freshNormalized) {
        var out = new ArrayList<String>();
        for (String seg : segments) {
            if (freshNormalized.contains(normalizeForDedup(seg))) {
                out.add(seg);
            }
        }
        return out;
    }

    /**
     * 全重复时的自动改写：从用户原话提取「尚未被已检索词段覆盖」的关键词短语。
     * 提取口径：按标点/空白切成短语，丢弃所有 2-gram 均已出现在已检索串中的短语，
     * 取最长的未覆盖短语（≤16 字）作为新检索词；无未覆盖短语返回空串。
     */
    static String deriveAlternativeQuery(String userText, java.util.Collection<String> searched) {
        if (userText == null || userText.isBlank()) {
            return "";
        }
        String best = "";
        for (String phrase : userText.split("[\\s，。？！,?!；;：:、（）()\\[\\]{}\"'「」]+")) {
            String p = phrase.trim();
            if (p.length() < 2 || p.length() > 16) {
                continue;
            }
            if (segmentCovered(p, searched)) {
                continue;
            }
            if (p.length() > best.length()) {
                best = p;
            }
        }
        return best;
    }

    // ------------------------------------------------------- 检索词清洗（防臆测词稀释相关性）

    /**
     * 清洗模型给出的检索词并返回<b>段列表</b>（词段级去重的输入）：
     * <ol>
     *   <li>去掉装饰引号「」""''；</li>
     *   <li>按管道/顿号拆成多段（模型爱输出「a | b | c」串）；</li>
     *   <li>丢弃问句段（含 ？/?）；</li>
     *   <li>有用户原话基准时，丢弃与原话零交集的臆测段（如用户只说 clickhouse
     *       却出现的「产品型号」「SKU」「保修政策」）；全被过滤则保留首段兜底；</li>
     *   <li>每段限长 40 字符。</li>
     * </ol>
     */
    static List<String> sanitizeSegments(String raw, String userText) {
        String q = raw == null ? "" : raw.trim()
                .replace("「", "").replace("」", "")
                .replace("\"", "").replace("'", "");
        if (q.isEmpty()) {
            return List.of();
        }
        String[] parts = q.split("\\s*[|｜、]\\s*");
        var kept = new java.util.LinkedHashSet<String>();
        for (String p : parts) {
            String seg = p.trim().replace("？", "").replace("?", "");
            if (seg.isEmpty()) {
                continue; // 问句/空段丢弃
            }
            if (userText == null || userText.isEmpty() || relevant(seg, userText)) {
                kept.add(limit(seg));
            }
        }
        if (kept.isEmpty()) {
            String first = parts[0].trim().replace("？", "").replace("?", "");
            return first.isEmpty() ? List.of() : List.of(limit(first));
        }
        return new ArrayList<>(kept);
    }

    /** 兼容入口：清洗为拼接短语（单测/展示用）。 */
    static String sanitizeQuery(String raw, String userText) {
        return String.join(" ", sanitizeSegments(raw, userText));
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
        return v.length() > 40 ? v.substring(0, 40) : v;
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
