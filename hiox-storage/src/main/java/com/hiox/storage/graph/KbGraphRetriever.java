package com.hiox.storage.graph;

import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.storage.mysql.entity.KbChunkEntity;
import com.hiox.storage.mysql.mapper.KbChunkMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Supplier;

/**
 * 知识图谱检索器（GraphRAG，参考 WeKnora ENTITY_SEARCH 插件）：
 * query 切词 → 实体名 CONTAINS 匹配（限开启图谱的启用库）→ 一跳邻居 →
 * 实体挂载的原文 chunk 回表（kb_chunk）作为补充证据并入归并。
 *
 * <p>结果级融合：与 FAQ/KB 向量、关键词三路在 EvidencePrefetchStep / KnowledgeSearchTool
 * 按统一 0~1 分数归并去重，本路命中是「实体名精确匹配」的高精度证据。
 * 图谱未启用/Neo4j 不可用/无命中一律返回空列表（无崩溃原则）。</p>
 */
public class KbGraphRetriever implements com.hiox.agent.retrieve.Retriever {

    /** 参与匹配的实体数上限与回表 chunk 上限（控制 Neo4j/MySQL 往返规模）。 */
    private static final int MATCH_NODE_LIMIT = 12;
    private static final int CHUNK_LOAD_LIMIT = 40;
    private static final int SNIPPET_CHARS = 400;

    private final Neo4jGraphStore store;
    private final KbChunkMapper chunkMapper;
    /** 开启图谱且启用的库 ID（实时读取，开关变更即时生效）。 */
    private final Supplier<List<String>> graphLibraries;

    public KbGraphRetriever(Neo4jGraphStore store, KbChunkMapper chunkMapper,
                            Supplier<List<String>> graphLibraries) {
        this.store = store;
        this.chunkMapper = chunkMapper;
        this.graphLibraries = graphLibraries;
    }

    @Override
    public List<RetrievedChunk> search(String query, int topK, Duration budget) {
        try {
            List<String> libs = graphLibraries == null ? List.of() : graphLibraries.get();
            if (libs.isEmpty() || !store.available()) {
                return List.of();
            }
            List<String> keywords = tokenize(query);
            if (keywords.isEmpty()) {
                return List.of();
            }
            List<Neo4jGraphStore.EntityHit> hits =
                    store.searchByKeywords(libs, keywords, MATCH_NODE_LIMIT);
            if (hits.isEmpty()) {
                return List.of();
            }
            // 收集实体挂载的 chunk（按实体命中顺序去重），回表取原文
            LinkedHashSet<Long> chunkIds = new LinkedHashSet<>();
            for (Neo4jGraphStore.EntityHit hit : hits) {
                for (String c : hit.chunks()) {
                    try {
                        chunkIds.add(Long.parseLong(c));
                    } catch (NumberFormatException ignoreBadId) {
                        // 非数字出处（异常数据）跳过
                    }
                    if (chunkIds.size() >= CHUNK_LOAD_LIMIT) {
                        break;
                    }
                }
                if (chunkIds.size() >= CHUNK_LOAD_LIMIT) {
                    break;
                }
            }
            if (chunkIds.isEmpty()) {
                return List.of();
            }
            List<KbChunkEntity> rows = chunkMapper.selectByIds(new ArrayList<>(chunkIds));
            // 实体名 → 检索标题（带类型与关系摘要，供模型理解证据来源）
            var out = new ArrayList<RetrievedChunk>(rows.size());
            for (KbChunkEntity row : rows) {
                Neo4jGraphStore.EntityHit owner = hits.stream()
                        .filter(h -> h.chunks().contains(String.valueOf(row.getChunkId())))
                        .findFirst().orElse(null);
                String title = owner == null ? "知识图谱"
                        : "图谱·" + owner.name() + (owner.type().isEmpty() ? "" : "（" + owner.type() + "）");
                out.add(new RetrievedChunk(row.getDocumentId(), title,
                        evidenceText(row.getContent(), owner), row.getPageNo(), GRAPH_EVIDENCE_SCORE));
            }
            return out;
        } catch (Exception e) {
            // 无崩溃原则：图谱检索失败返回空，回合按其余检索路继续
            return List.of();
        }
    }

    @Override
    public double lowScoreThreshold() {
        // 实体名匹配属高精度路：阈值低于向量路，避免图谱证据被"无有效证据"判定误伤
        return 0.5d;
    }

    /** 图谱证据固定分：实体名精确匹配为高精度证据，需与归一化 COSINE 的优质命中（约 0.78~0.85）同带竞争。 */
    public static final double GRAPH_EVIDENCE_SCORE = 0.80d;

    /**
     * query 切词：拉丁/数字整词 + CJK 连续段二元切分（与 FULLTEXT ngram 粒度一致），
     * 去重后最多 8 个；单字关键词噪声过大不参与匹配。
     */
    static List<String> tokenize(String query) {
        List<String> out = new ArrayList<>();
        if (query == null || query.isBlank()) {
            return out;
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        StringBuilder latin = new StringBuilder();
        StringBuilder cjk = new StringBuilder();
        for (int i = 0; i <= query.length(); i++) {
            char ch = i < query.length() ? query.charAt(i) : ' ';
            if (Character.isLetterOrDigit(ch) && ch < 0x4E00) {
                latin.append(ch);
                flushCjk(cjk, seen);
            } else if (ch >= 0x4E00 && ch <= 0x9FFF) {
                cjk.append(ch);
                flushLatin(latin, seen);
            } else {
                flushLatin(latin, seen);
                flushCjk(cjk, seen);
            }
        }
        seen.forEach(k -> {
            if (out.size() < 8) {
                out.add(k);
            }
        });
        return out;
    }

    private static void flushLatin(StringBuilder sb, LinkedHashSet<String> seen) {
        if (!sb.isEmpty()) {
            String w = sb.toString().toLowerCase();
            if (w.length() >= 2) {
                seen.add(w);
            }
            sb.setLength(0);
        }
    }

    /** CJK 连续段切二元组：3 字段 → 全x/xx/x 保留两个 2-gram；2 字段原样；1 字段丢弃。 */
    private static void flushCjk(StringBuilder sb, LinkedHashSet<String> seen) {
        if (!sb.isEmpty()) {
            String seg = sb.toString();
            if (seg.length() == 2) {
                seen.add(seg);
            } else if (seg.length() > 2) {
                for (int i = 0; i + 2 <= seg.length(); i++) {
                    seen.add(seg.substring(i, i + 2));
                }
            }
            sb.setLength(0);
        }
    }

    /**
     * 证据文本 = 原文切片 + 一跳关联摘要（参考 WeKnora ENTITY_SEARCH 的关系带回）：
     * 同一实体在其他文档中的知识以「A—关系→B」一行缀在片尾，模型可据此关联离散知识。
     */
    static String evidenceText(String content, Neo4jGraphStore.EntityHit owner) {
        String base = snippet(content);
        if (owner == null || owner.relations().isEmpty()) {
            return base;
        }
        String rel = owner.relations().stream()
                .limit(5)
                .map(r -> r.sourceName() + "—" + r.type() + "→" + r.targetName())
                .reduce((a, b) -> a + "；" + b)
                .orElse("");
        return rel.isBlank() ? base : base + "\n[图谱关联] " + rel;
    }

    private static String snippet(String content) {
        String t = content == null ? "" : content.strip();
        return t.length() <= SNIPPET_CHARS ? t : t.substring(0, SNIPPET_CHARS);
    }
}
