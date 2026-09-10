package com.hiox.rag;

import com.hiox.model.embed.EmbeddingClient;

import java.util.List;
import java.util.Optional;

/** 块存储端口。P0 内存实现；生产 MySQL 实现（文本 + FULLTEXT 关键词召回），向量统一在 Milvus。 */
public interface ChunkStore {

    /** 幂等写入：同 docId 先删旧再插新（整文档重摄取语义）。 */
    void replaceDocument(String docId, List<Chunk> chunks);

    void remove(String docId);

    List<Chunk> all();

    int count();

    Optional<String> titleOf(String docId);

    /**
     * 归档元数据回写：原文件的对象存储键与 MIME（后台在线预览用）。
     * 默认空实现（内存态无档案）；MySQL 实现落 kb_document 行。
     */
    default void updateArchiveMeta(String docId, String mime, String ossKey) {
    }

    /** 文件元信息（上传端提取，随文档行持久化）。 */
    record FileInfo(String fileName, String title, String fileType, String mime,
                    long fileSize, String sha256) {
    }

    /**
     * 带文件元信息的幂等写入：docId 建议用 sha256（内容寻址，同内容重传即覆盖并 version+1）。
     * 默认实现丢弃元信息（内存态），MySQL 实现全量落库。
     */
    default void replaceDocument(String docId, List<Chunk> chunks, FileInfo info) {
        replaceDocument(docId, chunks);
    }

    /**
     * 带文件元信息 + 向量模型的重摄取写入（embedding 为 null 时用默认向量模型）。
     * 默认实现忽略模型参数，交给 MySQL/Milvus 实现路由。
     */
    default void replaceDocument(String docId, List<Chunk> chunks, FileInfo info, EmbeddingClient embedding) {
        replaceDocument(docId, chunks, info);
    }
}
