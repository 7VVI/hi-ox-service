package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.KbDocumentEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * kb_document 文档级元数据 Mapper。
 * 表/列名相关 SQL 迁 XML（resources/mapper/KbDocumentMapper.xml）；
 * 无表名的简单语句保留注解。
 */
public interface KbDocumentMapper {

    /** 全元信息 upsert（docId=sha256）：同内容重传 = 覆盖元数据并 version+1。SQL 在 XML。 */
    int upsert(KbDocumentEntity doc);

    @Select("SELECT * FROM kb_document WHERE doc_id = #{docId}")
    KbDocumentEntity selectById(@Param("docId") String docId);

    @Select("SELECT title FROM kb_document WHERE doc_id = #{docId}")
    String selectTitleById(@Param("docId") String docId);

    /** 按内容摘要查文档（sha256 去重：同内容重传复用 docId 覆盖）。 */
    @Select("SELECT * FROM kb_document WHERE sha256 = #{sha256} LIMIT 1")
    KbDocumentEntity selectBySha256(@Param("sha256") String sha256);

    /** 归档元数据回写（原文件 OSS 键 + MIME，后台在线预览用）。 */
    @Update("UPDATE kb_document SET mime = #{mime}, oss_key = #{ossKey} WHERE doc_id = #{docId}")
    int updateArchiveMeta(@Param("docId") String docId,
                          @Param("mime") String mime,
                          @Param("ossKey") String ossKey);

    /** 待处理任务：PENDING（含等待自动重试的行，retry_count < 上限由服务层判断）。 */
    @Select("SELECT * FROM kb_document WHERE status = 'PENDING' ORDER BY ingested_at LIMIT 5")
    java.util.List<KbDocumentEntity> selectProcessable();

    /** 启动恢复：上次进程中断遗留的 PROCESSING 行放回队列。 */
    @Update("UPDATE kb_document SET status = 'PENDING' WHERE status = 'PROCESSING'")
    int resetProcessingToPending();

    /** 任务态流转：PENDING→PROCESSING→READY/FAILED(PENDING 重试)。 */
    @Update("UPDATE kb_document SET status = #{status}, retry_count = #{retryCount}, "
            + "last_error = #{lastError}, chunk_count = #{chunkCount} WHERE doc_id = #{docId}")
    int updateTaskState(@Param("docId") String docId,
                        @Param("status") String status,
                        @Param("retryCount") Integer retryCount,
                        @Param("lastError") String lastError,
                        @Param("chunkCount") Integer chunkCount);

    @Delete("DELETE FROM kb_document WHERE doc_id = #{docId}")
    int deleteByDocId(@Param("docId") String docId);
}
