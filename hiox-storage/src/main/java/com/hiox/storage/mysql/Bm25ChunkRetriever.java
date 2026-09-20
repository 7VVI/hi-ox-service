package com.hiox.storage.mysql;

import com.hiox.agent.retrieve.RetrievedChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * KB 分块 BM25 词法检索器（Retriever 扩展点）：{@link Bm25Index} 内存倒排索引 +
 * MySQL kb_chunk 全量装载。相较 MySQL FULLTEXT（TF-IDF 变体、分数按最大值归一会膨胀），
 * BM25 提供 idf 加权的绝对分，且不再依赖数据库分词配置。
 *
 * <p>索引在启动时后台构建，之后按 TTL 惰性重建（stale-while-revalidate：查询命中过期
 * 即触发后台重建，当次仍用旧索引服务，重建期间不阻塞、不重复）——知识库增删后最迟
 * 一个刷新周期生效；库开关走查询期 docId 过滤，实时生效。任何失败返回空列表降级。</p>
 */
public final class Bm25ChunkRetriever implements com.hiox.agent.retrieve.Retriever {

    private static final Logger log = LoggerFactory.getLogger(Bm25ChunkRetriever.class);

    private final MySqlDatabase db;
    private final long refreshMs;
    private final double lowThreshold;
    private final AtomicBoolean rebuilding = new AtomicBoolean();
    private volatile Bm25Index index = Bm25Index.empty();
    private volatile long lastBuiltAt = 0;

    public Bm25ChunkRetriever(MySqlDatabase db, long refreshSeconds, double lowThreshold) {
        this.db = db;
        this.refreshMs = Math.max(5, refreshSeconds) * 1000L;
        this.lowThreshold = lowThreshold;
        scheduleRebuild();
    }

    public Bm25ChunkRetriever(MySqlDatabase db) {
        this(db, 60, 0.35d);
    }

    @Override
    public List<RetrievedChunk> search(String query, int topK, Duration budget) {
        try {
            long now = System.currentTimeMillis();
            if (now - lastBuiltAt > refreshMs) {
                scheduleRebuild(); // 过期即后台重建，当次用旧索引
            }
            Set<String> enabled = db.enabledLibraryDocIds();
            Bm25Index idx = index;
            var out = new ArrayList<RetrievedChunk>(topK);
            for (Bm25Index.Hit h : idx.search(query, topK, enabled::contains)) {
                out.add(new RetrievedChunk(h.doc().docId(), h.doc().title(),
                        snippet(h.doc().content()), h.doc().pageNo(), round(h.score())));
            }
            return out;
        } catch (Exception e) {
            log.warn("[bm25] search failed: {}", e.toString());
            return List.of();
        }
    }

    @Override
    public double lowScoreThreshold() {
        return lowThreshold;
    }

    /** 全量装载 kb_chunk（含未启用库，开关在查询期过滤）并原子替换索引。 */
    private void rebuild() {
        long t0 = System.currentTimeMillis();
        var docs = new ArrayList<Bm25Index.Doc>();
        String sql = """
                SELECT c.document_id, c.title, c.page_no, c.content
                FROM kb_chunk c
                JOIN kb_document d ON d.doc_id = c.document_id
                JOIN kb_library l ON l.library_id = d.library_id
                ORDER BY c.document_id""";
        try (var c = db.conn(); var ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Integer pageNo = rs.getInt("page_no");
                if (rs.wasNull()) {
                    pageNo = null;
                }
                docs.add(new Bm25Index.Doc(rs.getString("document_id"), rs.getString("title"),
                        pageNo, rs.getString("content") == null ? "" : rs.getString("content")));
            }
        } catch (Exception e) {
            log.warn("[bm25] index rebuild failed, keep old index: {}", e.toString());
            return;
        }
        Bm25Index next = new Bm25Index(docs);
        if (next.size() == 0 && lastBuiltAt > 0) {
            return; // 全量装载偶发空结果时保留旧索引，避免瞬时抖动清空词法路
        }
        index = next;
        lastBuiltAt = System.currentTimeMillis();
        log.info("[bm25] 索引就绪：{} 分块，耗时 {} ms", next.size(), lastBuiltAt - t0); // lastBuiltAt 刚刷新，差值即耗时
    }

    private void scheduleRebuild() {
        if (!rebuilding.compareAndSet(false, true)) {
            return;
        }
        Thread.ofVirtual().name("bm25-index-rebuild").start(() -> {
            try {
                rebuild();
            } finally {
                rebuilding.set(false);
            }
        });
    }

    private static String snippet(String text) {
        String one = text.replaceAll("\\s+", " ").trim();
        return one.length() > 260 ? one.substring(0, 260) + "…" : one;
    }

    private static double round(double v) {
        return Math.round(v * 1000d) / 1000d;
    }
}
