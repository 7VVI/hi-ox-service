package com.hiox.storage.mysql;

import com.hiox.rag.Chunk;
import com.hiox.rag.ChunkStore;
import com.hiox.storage.milvus.MilvusKbChunkStore;
import com.hiox.storage.mysql.entity.KbDocumentEntity;
import com.hiox.storage.mysql.leaf.LeafIdGenerator;
import com.hiox.storage.mysql.mapper.KbChunkMapper;
import com.hiox.storage.mysql.mapper.KbDocumentMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;

/**
 * 知识块存储（MySQL / MyBatis-Plus）：文本与元数据的事实源，
 * 关键词召回由 content 列 FULLTEXT ngram 索引承担。
 * 删旧/插新/文档元数据 upsert 在同一事务内原子提交。
 *
 * <p>主键：chunk_id 由 Leaf 号段发号器生成（biz_tag=kb_chunk），不用自增。</p>
 *
 * <p>向量镜像：配置了 {@link MilvusKbChunkStore} 时，事务提交后 best-effort 同步
 * 分块向量到 Milvus（失败仅告警降级，不影响 MySQL 侧数据一致性）。</p>
 */
public final class MySqlChunkStore implements ChunkStore {

    private final KbChunkMapper chunks;
    private final KbDocumentMapper documents;
    private final TransactionTemplate tx;
    /** 可选向量镜像（null = 未配置 Milvus/Embedding，仅 MySQL 关键词召回）。 */
    private final MilvusKbChunkStore vectorMirror;
    /** Leaf 号段发号器（chunk_id 发号；null = 旧装配，chunk_id 退化为自增列）。 */
    private final LeafIdGenerator leaf;

    public MySqlChunkStore(KbChunkMapper chunks, KbDocumentMapper documents, TransactionTemplate tx) {
        this(chunks, documents, tx, null, null);
    }

    public MySqlChunkStore(KbChunkMapper chunks, KbDocumentMapper documents, TransactionTemplate tx,
                           MilvusKbChunkStore vectorMirror, LeafIdGenerator leaf) {
        this.chunks = chunks;
        this.documents = documents;
        this.tx = tx;
        this.vectorMirror = vectorMirror;
        this.leaf = leaf;
    }

    @Override
    public void replaceDocument(String docId, List<Chunk> chunkList) {
        replaceDocument(docId, chunkList, null);
    }

    @Override
    public void replaceDocument(String docId, List<Chunk> chunkList, FileInfo info) {
        replaceDocument(docId, chunkList, info, null);
    }

    @Override
    public void replaceDocument(String docId, List<Chunk> chunkList, FileInfo info,
                                com.hiox.model.embed.EmbeddingClient embedding) {
        tx.executeWithoutResult(status -> {
            chunks.deleteByDocument(docId);
            // 先 upsert 文档行再插 chunk：kb_chunk.document_id 外键引用 kb_document
            var doc = new KbDocumentEntity();
            doc.setDocId(docId);
            doc.setTitle(chunkList.isEmpty() ? docId : chunkList.get(0).title());
            doc.setChunkCount(chunkList.size());
            doc.setVersion(1);
            if (info != null) {
                doc.setLibraryId(attachLibraryId(info));
                doc.setFileName(nz(info.fileName()));
                doc.setTitle(nz(info.title()).isEmpty()
                        ? doc.getTitle() : nz(info.title()));
                doc.setFileType(nz(info.fileType()));
                doc.setMime(nz(info.mime()));
                doc.setFileSize(info.fileSize());
                doc.setSha256(nz(info.sha256()));
            }
            documents.upsert(doc);
            // 批量插入：先发号再一次性多 VALUES 写入（500/批），避免逐条往返
            var rows = new java.util.ArrayList<com.hiox.storage.mysql.entity.KbChunkEntity>(chunkList.size());
            for (Chunk ch : chunkList) {
                var row = new com.hiox.storage.mysql.entity.KbChunkEntity();
                row.setChunkId(nextChunkId());
                row.setDocumentId(docId);
                row.setTitle(ch.title());
                row.setPageNo(ch.pageNo() <= 0 ? null : ch.pageNo());
                row.setContent(ch.text());
                rows.add(row);
            }
            for (int from = 0; from < rows.size(); from += 500) {
                chunks.insertChunks(rows.subList(from, Math.min(from + 500, rows.size())));
            }
        });
        if (vectorMirror != null) {
            // 事务已提交后再镜像向量；Milvus 失败不影响 MySQL 事实源
            vectorMirror.replaceDocument(docId, chunkList, embedding);
        }
    }

    /** FileInfo 不携带库归属（上传端经 attachDocument 挂库），透传 null 保持原值。 */
    private String attachLibraryId(FileInfo info) {
        return null;
    }

    private long nextChunkId() {
        return leaf == null ? System.nanoTime() : leaf.nextId("kb_chunk");
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    @Override
    public void remove(String docId) {
        // kb_document 行一并删除（ON DELETE CASCADE 级联清 chunks）；
        // 文档行是后台列表与预览回源的事实来源，只删 chunk 会让文档"幽灵"常驻
        int removed = documents.deleteByDocId(docId);
        if (removed == 0) {
            chunks.deleteByDocument(docId); // 无文档行（异常态）时兜底直删 chunk
        }
        if (vectorMirror != null) {
            vectorMirror.remove(docId);
        }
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

    @Override
    public void updateArchiveMeta(String docId, String mime, String ossKey) {
        documents.updateArchiveMeta(docId, mime, ossKey);
    }
}
