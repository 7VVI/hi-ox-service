package com.hiox.storage.pg;

import com.hiox.rag.Chunk;
import com.hiox.rag.ChunkStore;
import com.hiox.rag.LexicalHybridRetriever;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 知识块存储（PostgreSQL）。
 * tsv 列使用 simple 配置 + 与词法检索一致的双字组分词口径预填充，
 * 保证 PgHybridRetriever 的关键词路与开发态词法检索行为可对齐。
 */
public final class PgChunkStore implements ChunkStore {

    private final PgDatabase db;

    public PgChunkStore(PgDatabase db) {
        this.db = db;
    }

    @Override
    public void replaceDocument(String docId, List<Chunk> chunks) {
        try (var c = db.conn()) {
            c.setAutoCommit(false);
            try (var del = c.prepareStatement("DELETE FROM kb_chunk WHERE document_id=?")) {
                del.setString(1, docId);
                del.executeUpdate();
            }
            try (var ins = c.prepareStatement("""
                    INSERT INTO kb_chunk(document_id,title,page_no,content,tsv)
                    VALUES (?,?,?,?,
                            to_tsvector('simple', ?))""")) {
                for (Chunk ch : chunks) {
                    ins.setString(1, docId);
                    ins.setString(2, ch.title());
                    if (ch.pageNo() <= 0) ins.setNull(3, java.sql.Types.INTEGER);
                    else ins.setInt(3, ch.pageNo());
                    ins.setString(4, ch.text());
                    // 关键词路口径：与 LexicalHybridRetriever 相同的 CJK bigram
                    ins.setString(5, String.join(" ", LexicalHybridRetriever.tokenize(ch.text())));
                    ins.addBatch();
                }
                ins.executeBatch();
            }
            try (var up = c.prepareStatement("""
                    INSERT INTO kb_document(doc_id, title, chunk_count, ingested_at)
                    VALUES (?,?,?, now())
                    ON CONFLICT (doc_id) DO UPDATE SET
                      title=EXCLUDED.title, chunk_count=EXCLUDED.chunk_count,
                      ingested_at=now(), status='ACTIVE'""")) {
                String title = chunks.isEmpty() ? docId : chunks.get(0).title();
                up.setString(1, docId);
                up.setString(2, title);
                up.setInt(3, chunks.size());
                up.executeUpdate();
            }
            c.commit();
        } catch (SQLException e) {
            throw new IllegalStateException("知识块写库失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void remove(String docId) {
        try (var c = db.conn();
             var ps = c.prepareStatement("DELETE FROM kb_chunk WHERE document_id=?")) {
            ps.setString(1, docId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public List<Chunk> all() {
        var out = new ArrayList<Chunk>();
        try (var c = db.conn();
             var ps = c.prepareStatement(
                     "SELECT document_id,title,page_no,content FROM kb_chunk ORDER BY chunk_id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                int page = rs.getInt("page_no");
                out.add(new Chunk(rs.getString("document_id"), rs.getString("title"),
                        rs.wasNull() ? 0 : page, rs.getString("content")));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public int count() {
        try (var c = db.conn();
             var ps = c.createStatement();
             ResultSet rs = ps.executeQuery("SELECT COUNT(*) FROM kb_chunk")) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            return 0;
        }
    }

    @Override
    public Optional<String> titleOf(String docId) {
        try (var c = db.conn();
             var ps = c.prepareStatement("SELECT title FROM kb_document WHERE doc_id=?")) {
            ps.setString(1, docId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            return Optional.empty();
        }
    }
}
