package com.hiox.storage.pg.mapper;

import com.hiox.storage.pg.entity.KbChunkEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** kb_chunk 知识块 Mapper（tsv 关键词路由 SQL 侧维护）。 */
public interface KbChunkMapper {

    @Insert("""
            INSERT INTO kb_chunk(document_id, title, page_no, content, tsv)
            VALUES (#{documentId}, #{title}, #{pageNo}, #{content},
                    to_tsvector('simple', #{tsv}))""")
    int insertChunk(@Param("documentId") String documentId, @Param("title") String title,
                    @Param("pageNo") Integer pageNo, @Param("content") String content,
                    @Param("tsv") String tsv);

    @Delete("DELETE FROM kb_chunk WHERE document_id = #{docId}")
    int deleteByDocument(@Param("docId") String docId);

    @Select("""
            SELECT chunk_id AS chunkId, document_id AS documentId, title AS title,
                   page_no AS pageNo, content AS content
            FROM kb_chunk ORDER BY chunk_id ASC""")
    List<KbChunkEntity> selectAll();

    @Select("SELECT COUNT(*) FROM kb_chunk")
    long countAll();
}
