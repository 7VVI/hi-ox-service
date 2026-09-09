package com.hiox.storage.mysql;

import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * MySQL 关键词检索器（FULLTEXT ngram + MATCH AGAINST）：KB 分块的文本召回路。
 * ngram 内置二元分词，中英混排查询直接传原文，无需应用侧预分词。
 * 向量召回统一在 Milvus（MilvusFaqRetriever / MilvusKbChunkRetriever），MySQL 不存任何向量。
 *
 * <p>仅在 store.mode=mysql 时由装配层注册。</p>
 */
@Capability(com.hiox.agent.retrieve.Retriever.class)
public final class MySqlKeywordRetriever implements com.hiox.agent.retrieve.Retriever {

    private static final Logger log = LoggerFactory.getLogger(MySqlKeywordRetriever.class);

    private final MySqlDatabase db;
    private final double lowThreshold;

    public MySqlKeywordRetriever(MySqlDatabase db) {
        this(db, 0.35d);
    }

    public MySqlKeywordRetriever(MySqlDatabase db, double lowThreshold) {
        this.db = db;
        this.lowThreshold = lowThreshold;
    }

    @Override
    public List<RetrievedChunk> search(String query, int topK, Duration budget) {
        long deadline = System.nanoTime() + budget.toNanos();
        Map<String, Double> kwScores = keywordLane(query, topK * 2, deadline);
        return rank(kwScores, topK);
    }

    // ---------------- 关键词召回 ----------------

    private record Row(String docId, String title, int pageNo, String content, double raw) {
    }

    /** @return key=docId|contentHash → 归一分(0~1)。 */
    private Map<String, Double> keywordLane(String query, int k, long deadlineNanos) {
        var out = new HashMap<String, Double>();
        if (System.nanoTime() > deadlineNanos) return out;
        if (query == null || query.isBlank()) return out;
        String sql = """
                SELECT c.document_id, c.title, c.page_no, c.content,
                       MATCH(c.content) AGAINST(? IN NATURAL LANGUAGE MODE) AS relevance
                FROM kb_chunk c
                JOIN kb_document d ON d.doc_id = c.document_id
                JOIN kb_library l ON l.library_id = d.library_id AND l.enabled = 1
                WHERE MATCH(c.content) AGAINST(? IN NATURAL LANGUAGE MODE)
                ORDER BY relevance DESC LIMIT ?""";
        try (var c = db.conn(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, query);
            ps.setString(2, query);
            ps.setInt(3, Math.max(1, k));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    var row = new Row(rs.getString(1), rs.getString(2),
                            nullableInt(rs, 3), rs.getString(4), rs.getDouble(5));
                    out.put(row.docId() + "|" + md5Hex(row.content()), row.raw());
                }
            }
        } catch (Exception e) {
            log.warn("[mysql-kw] keyword lane error: {}", e.toString());
        }
        return normalize01(out);
    }

    // ---------------- 排序与取回 ----------------

    private List<RetrievedChunk> rank(Map<String, Double> kw, int topK) {
        record S(String key, double score) {}
        var ranked = kw.entrySet().stream()
                .map(e -> new S(e.getKey(), e.getValue()))
                .sorted((a, b) -> Double.compare(b.score(), a.score()))
                .limit(topK)
                .toList();

        var out = new ArrayList<RetrievedChunk>(ranked.size());
        for (S s : ranked) {
            String[] parts = s.key().split("\\|", 2);
            String docId = parts[0];
            String digest = parts.length > 1 ? parts[1] : "";
            // 二次轻查询取正文摘要（topK 次小查询，池化连接成本低）
            fetch(docId, digest).ifPresent(c -> out.add(new RetrievedChunk(
                    docId, c.title(), snippet(c.content()), c.pageNo(), round(s.score()))));
        }
        return out;
    }

    private record ChunkRow(String title, String content, int pageNo) {
    }

    /** 按 docId+内容摘要取回标题/正文/页码。 */
    private Optional<ChunkRow> fetch(String docId, String shaPrefix) {
        String sql = """
                SELECT title, content, COALESCE(page_no,0) FROM kb_chunk
                WHERE document_id=? AND MD5(content)=? LIMIT 1""";
        try (var c = db.conn(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, docId);
            ps.setString(2, shaPrefix);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(new ChunkRow(rs.getString(1), rs.getString(2), rs.getInt(3)));
                }
            }
        } catch (Exception e) {
            log.debug("[mysql-kw] fetch failed for {}: {}", docId, e.toString());
        }
        return Optional.empty();
    }

    // ---------------- utils ----------------

    public static String md5Hex(String s) {
        try {
            var md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder(32);
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                               .append(Character.forDigit(b & 0xF, 16));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return String.valueOf(s.hashCode());
        }
    }

    private static Map<String, Double> normalize01(Map<String, Double> in) {
        double max = in.values().stream().mapToDouble(Double::doubleValue).max().orElse(0);
        if (max <= 0) return in;
        in.replaceAll((k, v) -> v / max);
        return in;
    }

    private static Integer nullableInt(ResultSet rs, int col) throws java.sql.SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private static String snippet(String text) {
        String one = text.replaceAll("\\s+", " ").trim();
        return one.length() > 260 ? one.substring(0, 260) + "…" : one;
    }

    private static double round(double v) {
        return Math.round(v * 1000d) / 1000d;
    }

    @Override
    public double lowScoreThreshold() {
        return lowThreshold;
    }
}
