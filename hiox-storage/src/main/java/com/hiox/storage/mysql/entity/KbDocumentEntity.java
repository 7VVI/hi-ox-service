package com.hiox.storage.mysql.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * kb_document 行实体（文档级元数据，chunk 内容在 kb_chunk）。
 * docId = 内容 sha256（内容寻址，同内容重传即覆盖）；
 * 向量不在 MySQL（分块向量镜像在 Milvus）。
 */
@TableName("kb_document")
public class KbDocumentEntity {

    @TableId
    private String docId;
    private String libraryId;
    /** 完整文件名（含后缀）。 */
    @TableField("file_name")
    private String fileName;
    /** 展示标题（不含后缀）。 */
    private String title;
    /** 扩展名小写（docx/pdf/xlsx...）。 */
    @TableField("file_type")
    private String fileType;
    private String mime;
    /** 字节数。 */
    @TableField("file_size")
    private Long fileSize;
    /** 内容 sha256（64 位十六进制）。 */
    private String sha256;
    private Integer version;
    private Integer chunkCount;
    private LocalDateTime ingestedAt;
    private String status;
    /** 原文件对象存储键（异步摄取 Worker 回源取字节）。 */
    @TableField("oss_key")
    private String ossKey;
    /** 文档级切片策略覆盖（NULL=用库默认）。 */
    private String sliceMode;
    /** 文档级策略参数 JSON。 */
    @TableField("slice_config")
    private String sliceConfig;
    /** 摄取失败自动重试次数。 */
    private Integer retryCount;
    /** 最近一次摄取失败原因。 */
    @TableField("last_error")
    private String lastError;
    /** 图谱抽取任务态：''(未启用)/PENDING/PROCESSING/READY/FAILED。 */
    @TableField("graph_status")
    private String graphStatus;
    /** 最近一次图谱抽取失败原因。 */
    @TableField("graph_error")
    private String graphError;
    /** 图谱抽取失败重试次数。 */
    @TableField("graph_retry_count")
    private Integer graphRetryCount;
    /** Wiki 生成任务态：''/PENDING/PROCESSING/READY/FAILED。 */
    @TableField("wiki_status")
    private String wikiStatus;
    /** 最近一次 Wiki 生成失败原因。 */
    @TableField("wiki_error")
    private String wikiError;
    /** Wiki 生成失败重试次数。 */
    @TableField("wiki_retry_count")
    private Integer wikiRetryCount;

    public String getDocId() { return docId; }
    public void setDocId(String docId) { this.docId = docId; }
    public String getLibraryId() { return libraryId; }
    public void setLibraryId(String libraryId) { this.libraryId = libraryId; }
    public String getFileName() { return fileName; }
    public void setFileName(String fileName) { this.fileName = fileName; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getFileType() { return fileType; }
    public void setFileType(String fileType) { this.fileType = fileType; }
    public String getMime() { return mime; }
    public void setMime(String mime) { this.mime = mime; }
    public Long getFileSize() { return fileSize; }
    public void setFileSize(Long fileSize) { this.fileSize = fileSize; }
    public String getSha256() { return sha256; }
    public void setSha256(String sha256) { this.sha256 = sha256; }
    public Integer getVersion() { return version; }
    public void setVersion(Integer version) { this.version = version; }
    public Integer getChunkCount() { return chunkCount; }
    public void setChunkCount(Integer chunkCount) { this.chunkCount = chunkCount; }
    public String getOssKey() { return ossKey; }
    public void setOssKey(String ossKey) { this.ossKey = ossKey; }
    public String getSliceMode() { return sliceMode; }
    public void setSliceMode(String sliceMode) { this.sliceMode = sliceMode; }
    public String getSliceConfig() { return sliceConfig; }
    public void setSliceConfig(String sliceConfig) { this.sliceConfig = sliceConfig; }
    public LocalDateTime getIngestedAt() { return ingestedAt; }
    public void setIngestedAt(LocalDateTime ingestedAt) { this.ingestedAt = ingestedAt; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Integer getRetryCount() { return retryCount; }
    public void setRetryCount(Integer retryCount) { this.retryCount = retryCount; }
    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }
    public String getGraphStatus() { return graphStatus; }
    public void setGraphStatus(String graphStatus) { this.graphStatus = graphStatus; }
    public String getGraphError() { return graphError; }
    public void setGraphError(String graphError) { this.graphError = graphError; }
    public Integer getGraphRetryCount() { return graphRetryCount; }
    public void setGraphRetryCount(Integer graphRetryCount) { this.graphRetryCount = graphRetryCount; }
    public String getWikiStatus() { return wikiStatus; }
    public void setWikiStatus(String wikiStatus) { this.wikiStatus = wikiStatus; }
    public String getWikiError() { return wikiError; }
    public void setWikiError(String wikiError) { this.wikiError = wikiError; }
    public Integer getWikiRetryCount() { return wikiRetryCount; }
    public void setWikiRetryCount(Integer wikiRetryCount) { this.wikiRetryCount = wikiRetryCount; }
}
