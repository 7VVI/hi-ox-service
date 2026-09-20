package com.hiox.storage.vector.pg;

import com.hiox.model.embed.EmbeddingClient;
import com.hiox.rag.Chunk;
import com.hiox.rag.faq.FaqEntry;
import com.hiox.storage.vector.FaqFilter;
import com.hiox.storage.vector.VectorFaqStore;
import com.hiox.storage.vector.VectorKbChunkStore;
import com.hiox.storage.vector.VectorWikiStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * pgvector 向量存储（单类实现 FAQ/KB/Wiki 三接口，独立 PG 数据源）：
 * <ul>
 *   <li>向量走 JDBC 文本协议 {@code '[0.1,…]'::vector}，不引第三方包；</li>
 *   <li>幂等建表：CREATE EXTENSION vector（失败仅告警，PG 侧需预装扩展）→ 三表 + HNSW cosine 索引；</li>
 *   <li>相似度归一与 Milvus 同口径：{@code (1 - (embedding <=> q) + 1) / 2} ∈ 0~1；</li>
 *   <li>FAQ 标量过滤为 SQL WHERE（数组列 GIN 索引），删除天然原子（无需 Milvus 的复查重试补丁）。</li>
 * </ul>
 *
 * <p>注意：FAQ 的事实源只在本存储，从 milvus 切换过来后存量 FAQ 需重新导入；
 * KB 分块与 Wiki 页是可重建镜像（重传文档/重建 Wiki 即可回填）。</p>
 */
public final class PgVectorStore implements VectorFaqStore, VectorKbChunkStore, VectorWikiStore {

    private static final Logger log = LoggerFactory.getLogger(PgVectorStore.class);

    private final DataSource dataSource;
    private final int dim;
    private final EmbeddingClient embedding;   // null = 未配置嵌入服务
    private volatile boolean ready;

    public PgVectorStore(DataSource dataSource, int dim, EmbeddingClient embedding) {
        this.dataSource = dataSource;
        this.dim = dim;
        this.embedding = embedding;
    }

    /** pgvector 实现恒为 "pgvector"。 */
    @Override
    public String type() {
        return "pgvector";
    }

    /** 数据源与嵌入服务均已配置才可用。 */
    @Override
    public boolean available() {
        return dataSource != null && embedding != null;
    }

    /** 幂等初始化：扩展 → 三表 → 索引（进程内只跑一次）。 */
    @Override
    public synchronized void ensureCollection() {
        if (ready) {
            return;
        }
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            try {
                st.execute("CREATE EXTENSION IF NOT EXISTS vector");
            } catch (SQLException extMissing) {
                log.warn("[pgvector] CREATE EXTENSION vector 失败（请由 DBA 预装扩展），后续建表可能失败: {}",
                        extMissing.toString());
            }
            st.execute("""
                    CREATE TABLE IF NOT EXISTS faq_knowledge (
                      id           bigserial PRIMARY KEY,
                      question     text NOT NULL,
                      answer       text NOT NULL DEFAULT '',
                      product_line varchar(64) NOT NULL DEFAULT '',
                      category     varchar(256) NOT NULL DEFAULT '',
                      problem_type varchar(64) NOT NULL DEFAULT 'OPERATE',
                      enabled      bigint NOT NULL DEFAULT 1,
                      models       text[] NOT NULL DEFAULT '{}',
                      error_codes  text[] NOT NULL DEFAULT '{}',
                      keywords     text[] NOT NULL DEFAULT '{}',
                      source       varchar(256) NOT NULL DEFAULT '',
                      embedding    vector(%d)
                    )""".formatted(dim));
            st.execute("CREATE INDEX IF NOT EXISTS idx_faq_embedding ON faq_knowledge USING hnsw (embedding vector_cosine_ops)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_faq_source ON faq_knowledge (source)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_faq_models ON faq_knowledge USING gin (models)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_faq_error_codes ON faq_knowledge USING gin (error_codes)");

            st.execute("""
                    CREATE TABLE IF NOT EXISTS kb_knowledge (
                      id        bigserial PRIMARY KEY,
                      doc_id    varchar(64) NOT NULL,
                      title     varchar(512) NOT NULL DEFAULT '',
                      page_no   int,
                      content   text NOT NULL DEFAULT '',
                      embedding vector(%d)
                    )""".formatted(dim));
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_doc ON kb_knowledge (doc_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_embedding ON kb_knowledge USING hnsw (embedding vector_cosine_ops)");

            st.execute("""
                    CREATE TABLE IF NOT EXISTS kb_wiki (
                      page_id    bigint PRIMARY KEY,
                      library_id varchar(64) NOT NULL,
                      doc_id     varchar(64) NOT NULL DEFAULT '',
                      title      varchar(512) NOT NULL DEFAULT '',
                      page_type  varchar(16) NOT NULL DEFAULT 'SUMMARY',
                      content    text NOT NULL DEFAULT '',
                      embedding  vector(%d)
                    )""".formatted(dim));
            st.execute("CREATE INDEX IF NOT EXISTS idx_wiki_library ON kb_wiki (library_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_wiki_embedding ON kb_wiki USING hnsw (embedding vector_cosine_ops)");
            log.info("[pgvector] schema 就绪（dims={}）", dim);
            ready = true;
        } catch (Exception e) {
            log.warn("[pgvector] schema 初始化失败（本轮跳过，下次重试）: {}", e.toString());
        }
    }

    @Override
    public int ingest(String source, List<FaqEntry> entries) {
        requireAvailable();
        ensureCollection();
        delete(FaqFilter.bySource(source));
        String sql = """
                INSERT INTO faq_knowledge(question, answer, product_line, category, problem_type,
                                          enabled, models, error_codes, keywords, source, embedding)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::vector)""";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            for (FaqEntry e : entries) {
                ps.setString(1, s0(e.getQuestion()));
                ps.setString(2, s0(e.getAnswer()));
                ps.setString(3, s0(e.getProductLine()));
                ps.setString(4, s0(e.getCategory()));
                ps.setString(5, e.getProblemType() == null || e.getProblemType().isBlank()
                        ? "OPERATE" : e.getProblemType());
                ps.setLong(6, 1L);
                ps.setString(7, toArrayLiteral(e.getModels()));
                ps.setString(8, toArrayLiteral(e.getErrorCodes()));
                ps.setString(9, toArrayLiteral(e.getKeywords()));
                ps.setString(10, s0(source));
                ps.setString(11, vectorLiteral(embedding.embedBatch(List.of(e.getQuestion())).get(0)));
                ps.addBatch();
            }
            ps.executeBatch();
            return entries.size();
        } catch (SQLException e) {
            throw new IllegalStateException("pgvector ingest 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<FaqHit> search(String query, int topK, long budgetMs) {
        if (!available()) {
            return List.of();
        }
        ensureCollection();
        String sql = """
                SELECT question, answer, source, category,
                       (1 - (embedding <=> ?::vector) + 1) / 2 AS score
                FROM faq_knowledge
                WHERE enabled = 1
                ORDER BY embedding <=> ?::vector
                LIMIT ?""";
        String vec = vectorLiteral(embedding.embedBatch(List.of(query)).get(0));
        List<FaqHit> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, vec);
            ps.setString(2, vec);
            ps.setInt(3, topK);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new FaqHit(rs.getString("question"),
                            rs.getString("answer") == null ? "" : rs.getString("answer"),
                            rs.getString("source") == null ? "" : rs.getString("source"),
                            rs.getString("category") == null ? "" : rs.getString("category"),
                            (float) rs.getDouble("score")));
                }
            }
            return out;
        } catch (SQLException e) {
            log.warn("[pgvector] search failed: {}", e.toString());
            return List.of();
        }
    }

    @Override
    public long insertEntry(FaqEntry entry, boolean enabled) {
        requireAvailable();
        ensureCollection();
        String sql = """
                INSERT INTO faq_knowledge(question, answer, product_line, category, problem_type,
                                          enabled, models, error_codes, keywords, source, embedding)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::vector)
                RETURNING id""";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, s0(entry.getQuestion()));
            ps.setString(2, s0(entry.getAnswer()));
            ps.setString(3, s0(entry.getProductLine()));
            ps.setString(4, s0(entry.getCategory()));
            ps.setString(5, entry.getProblemType() == null || entry.getProblemType().isBlank()
                    ? "OPERATE" : entry.getProblemType());
            ps.setLong(6, enabled ? 1L : 0L);
            ps.setString(7, toArrayLiteral(entry.getModels()));
            ps.setString(8, toArrayLiteral(entry.getErrorCodes()));
            ps.setString(9, toArrayLiteral(entry.getKeywords()));
            ps.setString(10, s0(entry.getSource()));
            ps.setString(11, vectorLiteral(embedding.embedBatch(List.of(entry.getQuestion())).get(0)));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        } catch (SQLException e) {
            log.warn("[pgvector] insertEntry failed: {}", e.toString());
            return -1;
        }
    }

    @Override
    public List<FaqRow> listEntries(FaqFilter filter, int limit) {
        if (!available()) {
            return List.of();
        }
        ensureCollection();
        StringBuilder sql = new StringBuilder("""
                SELECT id, question, answer, source, category, product_line, problem_type, enabled
                FROM faq_knowledge WHERE true""");
        List<Object> params = new ArrayList<>();
        appendFilter(sql, params, filter);
        sql.append(" ORDER BY id DESC LIMIT ?");
        params.add(Math.max(1, limit));
        List<FaqRow> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new FaqRow(rs.getLong("id"),
                            rs.getString("question"),
                            rs.getString("answer") == null ? "" : rs.getString("answer"),
                            rs.getString("source") == null ? "" : rs.getString("source"),
                            rs.getString("category") == null ? "" : rs.getString("category"),
                            rs.getString("product_line") == null ? "" : rs.getString("product_line"),
                            rs.getString("problem_type") == null ? "" : rs.getString("problem_type"),
                            rs.getLong("enabled") != 0));
                }
            }
            return out;
        } catch (SQLException e) {
            log.warn("[pgvector] listEntries failed: {}", e.toString());
            return List.of();
        }
    }

    @Override
    public long delete(FaqFilter filter) {
        requireAvailable();
        ensureCollection();
        StringBuilder sql = new StringBuilder("DELETE FROM faq_knowledge WHERE true");
        List<Object> params = new ArrayList<>();
        appendFilter(sql, params, filter);
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            bind(ps, params);
            return ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("[pgvector] delete failed: {}", e.toString());
            return -1;
        }
    }

    @Override
    public void flushBestEffort() {
        // PG 事务提交即持久，无需 flush
    }

    @Override
    public long count() {
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM faq_knowledge")) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception e) {
            log.warn("[pgvector] count failed: {}", e.toString());
            return -1;
        }
    }

    @Override
    public String describe() {
        return "pgvector faq_knowledge dims=" + dim;
    }

    // ------------------------------------------------------------- KB 分块

    @Override
    public void replaceDocument(String docId, List<Chunk> chunkList, EmbeddingClient embed) {
        if (!available()) {
            if (chunkList != null && !chunkList.isEmpty()) {
                log.warn("[pgvector] 向量存储/Embedding 未配置，跳过知识块向量镜像 docId={}", docId);
            }
            return;
        }
        EmbeddingClient client = embed == null ? embedding : embed;
        ensureCollection();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement del = conn.prepareStatement("DELETE FROM kb_knowledge WHERE doc_id = ?")) {
                del.setString(1, docId);
                del.executeUpdate();
            }
            String sql = "INSERT INTO kb_knowledge(doc_id, title, page_no, content, embedding) VALUES (?, ?, ?, ?, ?::vector)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (Chunk c : chunkList) {
                    ps.setString(1, c.docId());
                    ps.setString(2, clamp(c.title(), 512));
                    ps.setInt(3, c.pageNo() <= 0 ? 0 : c.pageNo());
                    ps.setString(4, clamp(c.text(), 8000));
                    ps.setString(5, vectorLiteral(client.embedBatch(List.of(c.text())).get(0)));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            conn.commit();
        } catch (Exception e) {
            log.warn("[pgvector] KB 镜像失败 docId={}（向量镜像暂时落后）: {}", docId, e.toString());
        }
    }

    @Override
    public void remove(String docId) {
        if (!available()) {
            return;
        }
        ensureCollection();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM kb_knowledge WHERE doc_id = ?")) {
            ps.setString(1, docId);
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("[pgvector] KB 镜像删除失败 docId={}: {}", docId, e.toString());
        }
    }

    @Override
    public List<KbHit> search(String query, int topK, long budgetMs, EmbeddingClient embed) {
        if (!available()) {
            return List.of();
        }
        EmbeddingClient client = embed == null ? embedding : embed;
        ensureCollection();
        String sql = """
                SELECT doc_id, title, page_no, content,
                       (1 - (embedding <=> ?::vector) + 1) / 2 AS score
                FROM kb_knowledge
                ORDER BY embedding <=> ?::vector
                LIMIT ?""";
        String vec = vectorLiteral(client.embedBatch(List.of(query)).get(0));
        List<KbHit> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, vec);
            ps.setString(2, vec);
            ps.setInt(3, topK);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer pageNo = rs.getObject("page_no") == null ? null : rs.getInt("page_no");
                    out.add(new KbHit(rs.getString("doc_id"),
                            rs.getString("title") == null ? "" : rs.getString("title"),
                            rs.getString("content") == null ? "" : rs.getString("content"),
                            pageNo, (float) rs.getDouble("score")));
                }
            }
            return out;
        } catch (SQLException e) {
            log.warn("[pgvector] KB search failed: {}", e.toString());
            return List.of();
        }
    }

    // ------------------------------------------------------------- Wiki 页

    @Override
    public void replacePage(long pageId, String libraryId, String docId,
                            String title, String pageType, String content) {
        if (!available()) {
            return;
        }
        ensureCollection();
        String sql = """
                INSERT INTO kb_wiki(page_id, library_id, doc_id, title, page_type, content, embedding)
                VALUES (?, ?, ?, ?, ?, ?, ?::vector)
                ON CONFLICT (page_id) DO UPDATE SET
                  library_id = EXCLUDED.library_id, doc_id = EXCLUDED.doc_id,
                  title = EXCLUDED.title, page_type = EXCLUDED.page_type,
                  content = EXCLUDED.content, embedding = EXCLUDED.embedding""";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, pageId);
            ps.setString(2, libraryId);
            ps.setString(3, docId == null ? "" : docId);
            ps.setString(4, clamp(title, 512));
            ps.setString(5, clamp(pageType, 16));
            ps.setString(6, clamp(content, 8000));
            ps.setString(7, vectorLiteral(embedding.embedBatch(List.of(title + "\n" + content)).get(0)));
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("[pgvector] wiki 镜像失败 pageId={}: {}", pageId, e.toString());
        }
    }

    @Override
    public void replaceLibrary(String libraryId, List<WikiRow> pages) {
        if (!available()) {
            return;
        }
        removeByLibrary(libraryId);
        for (WikiRow row : pages) {
            replacePage(row.pageId(), row.libraryId(), row.docId(), row.title(), row.pageType(), row.content());
        }
    }

    @Override
    public void removeByPage(long pageId) {
        if (!available()) {
            return;
        }
        ensureCollection();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM kb_wiki WHERE page_id = ?")) {
            ps.setLong(1, pageId);
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("[pgvector] wiki 删除失败 pageId={}: {}", pageId, e.toString());
        }
    }

    @Override
    public void removeByLibrary(String libraryId) {
        if (!available()) {
            return;
        }
        ensureCollection();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM kb_wiki WHERE library_id = ?")) {
            ps.setString(1, libraryId);
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("[pgvector] wiki 库删除失败 library={}: {}", libraryId, e.toString());
        }
    }

    @Override
    public List<WikiHit> search(String query, List<String> libraryIds, int topK, long budgetMs) {
        if (!available() || libraryIds == null || libraryIds.isEmpty()) {
            return List.of();
        }
        ensureCollection();
        String sql = """
                SELECT page_id, library_id, doc_id, title, page_type, content,
                       (1 - (embedding <=> ?::vector) + 1) / 2 AS score
                FROM kb_wiki
                WHERE library_id = ANY (?::text[])
                ORDER BY embedding <=> ?::vector
                LIMIT ?""";
        String vec = vectorLiteral(embedding.embedBatch(List.of(query)).get(0));
        List<WikiHit> out = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, vec);
            ps.setString(2, toArrayLiteral(libraryIds));
            ps.setString(3, vec);
            ps.setInt(4, topK);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new WikiHit(rs.getLong("page_id"),
                            rs.getString("library_id"),
                            rs.getString("doc_id"),
                            rs.getString("title") == null ? "" : rs.getString("title"),
                            rs.getString("page_type") == null ? "" : rs.getString("page_type"),
                            rs.getString("content") == null ? "" : rs.getString("content"),
                            (float) rs.getDouble("score")));
                }
            }
            return out;
        } catch (SQLException e) {
            log.warn("[pgvector] wiki search failed: {}", e.toString());
            return List.of();
        }
    }

    // ------------------------------------------------------------- internals

    private void requireAvailable() {
        if (!available()) {
            throw new IllegalStateException("向量存储/Embedding 未配置，无法操作 FAQ");
        }
    }

    /** FaqFilter → SQL WHERE 片段（AND 组合；textLike 为括号包裹的 OR）。 */
    private static void appendFilter(StringBuilder sql, List<Object> params, FaqFilter f) {
        if (f == null) {
            return;
        }
        if (f.id() != null) {
            sql.append(" AND id = ?");
            params.add(f.id());
        }
        if (f.ids() != null && !f.ids().isEmpty()) {
            sql.append(" AND id = ANY (?::bigint[])");
            params.add(toArrayLiteral(f.ids().stream().map(String::valueOf).toList()));
        }
        if (f.sourceEquals() != null && !f.sourceEquals().isBlank()) {
            sql.append(" AND source = ?");
            params.add(f.sourceEquals());
        }
        if (f.questionEquals() != null && !f.questionEquals().isBlank()) {
            sql.append(" AND question = ?");
            params.add(f.questionEquals());
        }
        if (f.textLike() != null && !f.textLike().isBlank()) {
            sql.append(" AND (question ILIKE ? OR answer ILIKE ?)");
            params.add("%" + f.textLike() + "%");
            params.add("%" + f.textLike() + "%");
        }
    }

    private static void bind(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
    }

    /** float[] → pgvector 文本字面量（'[0.1,0.2,…]'）。 */
    static String vectorLiteral(float[] vec) {
        var sb = new StringBuilder(vec.length * 8 + 2).append('[');
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vec[i]);
        }
        return sb.append(']').toString();
    }

    /** List<String> → PG 数组字面量（'{"a","b"}'）。 */
    static String toArrayLiteral(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "{}";
        }
        var sb = new StringBuilder("{");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String v = list.get(i) == null ? "" : list.get(i).replace("\"", "\\\"");
            sb.append('"').append(v).append('"');
        }
        return sb.append('}').toString();
    }

    private static String clamp(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max));
    }

    private static String s0(String s) {
        return s == null ? "" : s;
    }

    /** 供 FaqFilter.sourceEqualsOnly 语义（仅按 source 删除）使用的链式便捷。 */
    private static FaqFilter sourceEqualsOnly(FaqFilter base, String source) {
        return new FaqFilter(null, null, source, null, null);
    }
}
