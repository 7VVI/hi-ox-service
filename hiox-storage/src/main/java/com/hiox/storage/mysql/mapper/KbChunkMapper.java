package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.KbChunkEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** kb_chunk 知识块 Mapper（关键词召回由 content 列的 FULLTEXT ngram 索引承担）。 */
public interface KbChunkMapper {

    /** 新增一条知识块切片。 */
    int insertChunk(@Param("chunkId") long chunkId, @Param("documentId") String documentId, @Param("title") String title,
                    @Param("pageNo") Integer pageNo, @Param("content") String content);

    /** 删除某文档的全部切片（重新切片/删除文档前清空）。 */
    int deleteByDocument(@Param("docId") String docId);

    /** 全量拉取切片（含正文，供向量库比对与重建）。 */
    List<KbChunkEntity> selectAll();

    /** 统计切片总数。 */
    long countAll();
}
