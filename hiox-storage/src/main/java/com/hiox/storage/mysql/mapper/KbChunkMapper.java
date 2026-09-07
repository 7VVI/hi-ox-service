package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.KbChunkEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** kb_chunk 知识块 Mapper（关键词召回由 content 列的 FULLTEXT ngram 索引承担）。 */
public interface KbChunkMapper {

    @Insert("""
            INSERT INTO kb_chunk(chunk_id, document_id, title, page_no, content)
            VALUES (#{chunkId}, #{documentId}, #{title}, #{pageNo}, #{content})""")
    int insertChunk(@Param("chunkId") long chunkId, @Param("documentId") String documentId, @Param("title") String title,
                    @Param("pageNo") Integer pageNo, @Param("content") String content);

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
