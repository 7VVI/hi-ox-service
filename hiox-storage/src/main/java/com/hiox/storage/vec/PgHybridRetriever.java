package com.hiox.storage.vec;

import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.common.spi.Capability;
import com.hiox.model.embed.EmbeddingClient;
import com.hiox.rag.LexicalHybridRetriever;
import com.hiox.storage.pg.PgDatabase;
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
 * pgvector + tsvector 混合检索器（架构文档 §9.3 云形态）：
 *
 * <pre>
 * 向量路:  embedding &lt;=&gt; :queryVec ::vector         ORDER BY 距离 → 余弦相似度归一
 * 关键词路: ts_rank(tsv, plainto_tsquery('simple', bigrams)) → 归一
 * 融合:    score = wVec*vecNorm + wKw*kwNorm（wVec=0.6 / kw=0.4；无向量能力时自动全权关键词）
 * </pre>
 *
 * 仅在 store.mode=postgres 且 pgvector 可用时由装配层注册；
 * 嵌入客户端未配置时向量路自动缺席（可后补 bge-m3 等服务）。
 */
@Capability(com.hiox.agent.retrieve.Retriever.class)
public final class PgHybridRetriever implements com.hiox.agent.retrieve.Retriever {

    private static final Logger log = LoggerFactory.getLogger(PgHybridRetriever.class);

    private final PgDatabase db;
    private final EmbeddingClient embedding;   // 可为 null（无嵌入配置）
    private final double lowThreshold;

    public PgHybridRetriever(PgDatabase db, EmbeddingClient embedding) {
        this(db, embedding, 0.35d);
    }

    public PgHybridRetriever(PgDatabase db, EmbeddingClient embedding, double lowThreshold) {
        this.db = db;
        this.embedding = embedding;
        this.lowThreshold = lowThreshold;
    }

    @Override
    public List<RetrievedChunk> search(String query, int topK, Duration budget) {
        long deadline = System.nanoTime() + budget.toNanos();
        Map<String, Double> vecScores = vectorLane(query, topK * 2,
                deadline - minNanos(Duration.ofMillis(400)));
        Map<String, Double> kwScores = keywordLane(query, topK * 2,
                deadline - minNanos(Duration.ofMillis(200)));
        return fuse(vecScores, kwScores, topK);
    }

    // ---------------- 两路召回 ----------------

    private record Row(String docId, String title, int pageNo, String content, double raw) {
    }

    /** @return key=docId|contentHash → 归一分(0~1)。 */
    private Map<String, Double> vectorLane(String query, int k, long deadlineNanos) {
        var out = new HashMap<String, Double>();
        if (embedding == null || !db.vectorCapable() || System.nanoTime() > deadlineNanos) {
            return out;
        }
        float[] qv;
        try {
            qv = embedding.embed(query);
        } catch (Exception e) {
            log.warn("[pg-hybrid] embed failed, vector lane skipped: {}", e.toString());
            return out;
        }
        String vecLiteral = toVectorLiteral(qv);
        String sql = """
                SELECT document_id,title,page_no,content,
                       1 - (embedding <=> ?::vector) AS sim
                FROM kb_chunk
                WHERE embedding IS NOT NULL
                ORDER BY embedding <=> ?::vector LIMIT ?""";
        try (var c = db.conn(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, vecLiteral);
            ps.setString(2, vecLiteral);
            ps.setInt(3, Math.max(1, k));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    var row = new Row(rs.getString(1), rs.getString(2),
                            nullableInt(rs, 3), rs.getString(4), rs.getDouble(5));
                    put(out, row, clamp01(row.raw()));
                }
            }
        } catch (Exception e) {
            log.warn("[pg-hybrid] vector lane error: {}", e.toString());
        }
        return normalize01(out);
    }

    private Map<String, Double> keywordLane(String query, int k, long deadlineNanos) {
        var out = new HashMap<String, Double>();
        if (System.nanoTime() > deadlineNanos) return out;
        String tokens = String.join(" ", LexicalHybridRetriever.tokenize(query));
        if (tokens.isBlank()) return out;
        String sql = """
                SELECT document_id,title,page_no,content,
                       ts_rank(tsv, plainto_tsquery('simple', ?)) AS rank
                FROM kb_chunk WHERE tsv @@ plainto_tsquery('simple', ?)
                ORDER BY rank DESC LIMIT ?""";
        try (var c = db.conn(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, tokens);
            ps.setString(2, tokens);
            ps.setInt(3, Math.max(1, k));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    var row = new Row(rs.getString(1), rs.getString(2),
                            nullableInt(rs, 3), rs.getString(4), rs.getDouble(5));
                    put(out, row, row.raw());
                }
            }
        } catch (Exception e) {
            log.warn("[pg-hybrid] keyword lane error: {}", e.toString());
        }
        return normalize01(out);
    }

    // ---------------- 融合 ----------------

    private List<RetrievedChunk> fuse(Map<String, Double> vec, Map<String, Double> kw, int topK) {
        boolean useVec = !vec.isEmpty();
        var merged = new HashMap<String, double[]>(); // {vecScore, kwScore}
        for (var e : kw.entrySet()) {
            merged.put(e.getKey(), new double[]{vec.getOrDefault(e.getKey(), 0d), e.getValue()});
        }
        for (var e : vec.entrySet()) {
            merged.merge(e.getKey(), new double[]{e.getValue(), 0d},
                    (a, b) -> new double[]{Math.max(a[0], b[0]), Math.max(a[1], b[1])});
        }

        record S(String key, double score) {}
        var ranked = merged.entrySet().stream()
                .map(e -> new S(e.getKey(),
                        useVec ? 0.6d * e.getValue()[0] + 0.4d * e.getValue()[1]
                               : e.getValue()[1]))
                .sorted((a, b) -> Double.compare(b.score(), a.score()))
                .limit(topK)
                .toList();

        var out = new ArrayList<RetrievedChunk>(ranked.size());
        for (S s : ranked) {
            String[] parts = s.key().split("\\|", 2);
            String docId = parts[0];
            String digest = parts.length > 1 ? parts[1] : "";
            // 内容与标题从任一路缓存已丢失——二次轻查询取正文摘要
            fetch(docId, digest).ifPresent(c -> out.add(new RetrievedChunk(
                    docId, c.title(), snippet(c.content()), c.pageNo(), round(s.score()))));
        }
        return out;
    }

    private record ChunkRow(String title, String content, int pageNo) {
    }

    /** 按 docId+内容摘要取回标题/正文/页码（topK 次小查询，池化连接成本低）。 */
    private Optional<ChunkRow> fetch(String docId, String shaPrefix) {
        String sql = """
                SELECT title, content, COALESCE(page_no,0) FROM kb_chunk
                WHERE document_id=? AND md5(content)=? LIMIT 1""";
        try (var c = db.conn(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, docId);
            ps.setString(2, shaPrefix);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(new ChunkRow(rs.getString(1), rs.getString(2), rs.getInt(3)));
                }
            }
        } catch (Exception e) {
            log.debug("[pg-hybrid] fetch failed for {}: {}", docId, e.toString());
        }
        return Optional.empty();
    }

    // ---------------- utils ----------------

    private static void put(Map<String, Double> map, Row row, double v) {
        map.put(row.docId() + "|" + md5Hex(row.content()), v);
    }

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

    private static String toVectorLiteral(float[] vec) {
        var sb = new StringBuilder("[");
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(vec[i]);
        }
        return sb.append(']').toString();
    }

    private static Integer nullableInt(ResultSet rs, int col) throws java.sql.SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private static long minNanos(Duration d) {
        return d.toNanos();
    }

    private static double clamp01(double v) {
        return Math.max(0, Math.min(1, v));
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
