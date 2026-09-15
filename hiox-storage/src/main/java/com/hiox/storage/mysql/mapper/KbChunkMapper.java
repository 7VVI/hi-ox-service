package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.KbChunkEntity;
import com.hiox.storage.mysql.vo.KbChunkItemVO;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** kb_chunk 知识块 Mapper（关键词召回由 content 列的 FULLTEXT ngram 索引承担）。 */
public interface KbChunkMapper {

    /** 批量插入切片（单条 INSERT 多 VALUES，减少摄取时的往返次数）。 */
    int insertChunks(@Param("list") List<KbChunkEntity> list);

    /** 删除某文档的全部切片（重新切片/删除文档前清空）。 */
    int deleteByDocument(@Param("docId") String docId);

    /** 全量拉取切片（含正文，供向量库比对与重建）。 */
    List<KbChunkEntity> selectAll();

    /** 统计切片总数。 */
    long countAll();

    /** 文档切片分页（chunk_id 升序 = 切片顺序；q 模糊匹配标题/正文，空串不过滤）。 */
    List<KbChunkItemVO> selectByDocument(@Param("docId") String docId, @Param("q") String q,
                                         @Param("limit") int limit, @Param("offset") long offset);

    /** 文档切片计数（筛选条件同 selectByDocument）。 */
    long countByDocument(@Param("docId") String docId, @Param("q") String q);

    /** 按 chunk_id 批量取切片（图谱检索回表取实体挂载的原文；失效 id 自然跳过）。 */
    List<KbChunkEntity> selectByIds(@Param("ids") List<Long> ids);
}
