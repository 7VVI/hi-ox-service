package com.hiox.rag;

import java.util.List;
import java.util.Optional;

/** 块存储端口。P0 内存实现；生产切换 pgvector+全文索引实现，接口不变。 */
public interface ChunkStore {

    /** 幂等写入：同 docId 先删旧再插新（整文档重摄取语义）。 */
    void replaceDocument(String docId, List<Chunk> chunks);

    void remove(String docId);

    List<Chunk> all();

    int count();

    Optional<String> titleOf(String docId);
}
