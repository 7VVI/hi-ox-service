package com.hiox.storage.pg.mapper;

import com.hiox.storage.pg.entity.KbDocumentEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** kb_document 文档级元数据 Mapper（幂等 upsert + 标题查询）。 */
public interface KbDocumentMapper {

    @Insert("""
            INSERT INTO kb_document(doc_id, title, chunk_count, ingested_at)
            VALUES (#{docId}, #{title}, #{chunkCount}, now())
            ON CONFLICT (doc_id) DO UPDATE SET
              title = EXCLUDED.title,
              chunk_count = EXCLUDED.chunk_count,
              ingested_at = now(),
              status = 'ACTIVE'""")
    int upsert(KbDocumentEntity doc);

    @Select("SELECT doc_id AS docId, title AS title, chunk_count AS chunkCount, "
            + "status AS status FROM kb_document WHERE doc_id = #{docId}")
    KbDocumentEntity selectById(@Param("docId") String docId);

    @Select("SELECT title FROM kb_document WHERE doc_id = #{docId}")
    String selectTitleById(@Param("docId") String docId);
}
