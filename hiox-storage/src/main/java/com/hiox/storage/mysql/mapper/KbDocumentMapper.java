package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.KbDocumentEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * kb_document 文档级元数据 Mapper。
 * 表/列名相关 SQL 全部维护在 resources/mapper/KbDocumentMapper.xml。
 */
public interface KbDocumentMapper {

    /** 全元信息 upsert（docId=sha256）：同内容重传 = 覆盖元数据并 version+1，任务态重置 PENDING。 */
    int upsert(KbDocumentEntity doc);

    /** 按文档 ID 查全量元数据；不存在返回 null。 */
    KbDocumentEntity selectById(@Param("docId") String docId);

    /** 按文档 ID 查标题；不存在返回 null。 */
    String selectTitleById(@Param("docId") String docId);

    /** 按内容摘要查文档（sha256 去重：同内容重传复用 docId 覆盖）。 */
    KbDocumentEntity selectBySha256(@Param("sha256") String sha256);

    /** 归档元数据回写（原文件 OSS 键 + MIME，后台在线预览用）。 */
    int updateArchiveMeta(@Param("docId") String docId,
                          @Param("mime") String mime,
                          @Param("ossKey") String ossKey);

    /** 重命名文档（title=不含后缀的展示名，fileName=完整文件名）。 */
    int renameDocument(@Param("docId") String docId, @Param("title") String title,
                       @Param("fileName") String fileName);

    /** 待处理任务：PENDING（含等待自动重试的行，retry_count < 上限由服务层判断）。 */
    List<KbDocumentEntity> selectProcessable();

    /** 启动恢复：上次进程中断遗留的 PROCESSING 行放回队列。 */
    int resetProcessingToPending();

    /** 任务态流转：PENDING→PROCESSING→READY/FAILED(PENDING 重试)，同时记录重试次数/错误/切片数。 */
    int updateTaskState(@Param("docId") String docId,
                        @Param("status") String status,
                        @Param("retryCount") Integer retryCount,
                        @Param("lastError") String lastError,
                        @Param("chunkCount") Integer chunkCount);

    /** 删除文档元数据记录（切片由 KbChunkMapper 单独清理）。 */
    int deleteByDocId(@Param("docId") String docId);

    // ------------------------------------------------------- 图谱 / Wiki 任务态

    /** 图谱抽取待处理：PENDING 且库开启图谱与启用的 READY 文档。 */
    List<KbDocumentEntity> selectGraphProcessable();

    /** Wiki 生成待处理：PENDING 且库开启 Wiki 与启用的 READY 文档。 */
    List<KbDocumentEntity> selectWikiProcessable();

    /** 图谱任务态流转：PENDING→PROCESSING→READY/FAILED（retryCount+error 同步记录）。 */
    int updateGraphState(@Param("docId") String docId, @Param("status") String status,
                         @Param("retryCount") Integer retryCount, @Param("error") String error);

    /** Wiki 任务态流转：同 updateGraphState。 */
    int updateWikiState(@Param("docId") String docId, @Param("status") String status,
                        @Param("retryCount") Integer retryCount, @Param("error") String error);

    /** 启动恢复：中断的图谱抽取 PROCESSING 行放回队列。 */
    int resetGraphProcessingToPending();

    /** 启动恢复：中断的 Wiki 生成 PROCESSING 行放回队列。 */
    int resetWikiProcessingToPending();

    /** 重建/入队单文档图谱抽取（retry 与错误清零）。 */
    int resetGraphQueue(@Param("docId") String docId);

    /** 重建/入队单文档 Wiki 生成（retry 与错误清零）。 */
    int resetWikiQueue(@Param("docId") String docId);

    /** 库级入队：该库全部 READY 文档重置图谱任务（开关打开/整体重建）。 */
    int enqueueGraphForLibrary(@Param("libraryId") String libraryId);

    /** 库级入队：该库全部 READY 文档重置 Wiki 任务。 */
    int enqueueWikiForLibrary(@Param("libraryId") String libraryId);
}
