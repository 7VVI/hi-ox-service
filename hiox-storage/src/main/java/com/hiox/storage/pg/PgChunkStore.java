package com.hiox.storage.pg;

import com.hiox.rag.Chunk;
import com.hiox.rag.ChunkStore;
import com.hiox.rag.Tokenizers;
import com.hiox.storage.pg.entity.KbDocumentEntity;
import com.hiox.storage.pg.mapper.KbChunkMapper;
import com.hiox.storage.pg.mapper.KbDocumentMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 知识块存储（PostgreSQL / MyBatis-Plus）。
 * tsv 列使用 simple 配置 + 与词法检索一致的双字组分词口径预填充，
 * 保证 PgHybridRetriever 的关键词路与开发态词法检索行为可对齐。
 * 删旧/插新/文档元数据 upsert 在同一事务内原子提交。
 */
public final class PgChunkStore implements ChunkStore {

    private final KbChunkMapper chunks;
    private final KbDocumentMapper documents;
    private final TransactionTemplate tx;

    public PgChunkStore(KbChunkMapper chunks, KbDocumentMapper documents, TransactionTemplate tx) {
        this.chunks = chunks;
        this.documents = documents;
        this.tx = tx;
    }

    @Override
    public void replaceDocument(String docId, List<Chunk> chunkList) {
        tx.executeWithoutResult(status -> {
            chunks.deleteByDocument(docId);
            for (Chunk ch : chunkList) {
                String tsv = String.join(" ", Tokenizers.tokenize(ch.text()));
                chunks.insertChunk(docId, ch.title(), ch.pageNo() <= 0 ? null : ch.pageNo(),
                        ch.text(), tsv);
            }
            var doc = new KbDocumentEntity();
            doc.setDocId(docId);
            doc.setTitle(chunkList.isEmpty() ? docId : chunkList.get(0).title());
            doc.setChunkCount(chunkList.size());
            documents.upsert(doc);
        });
    }

    @Override
    public void remove(String docId) {
        chunks.deleteByDocument(docId);
    }

    @Override
    public List<Chunk> all() {
        return chunks.selectAll().stream()
                .map(c -> new Chunk(c.getDocumentId(), c.getTitle(),
                        c.getPageNo() == null ? 0 : c.getPageNo(), c.getContent()))
                .toList();
    }

    @Override
    public int count() {
        return (int) chunks.countAll();
    }

    @Override
    public Optional<String> titleOf(String docId) {
        String title = documents.selectTitleById(docId);
        return title == null ? Optional.empty() : Optional.of(title);
    }
}
