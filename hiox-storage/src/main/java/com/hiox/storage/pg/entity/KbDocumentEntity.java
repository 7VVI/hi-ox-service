package com.hiox.storage.pg.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * kb_document 行实体（文档级元数据，chunk 内容在 kb_chunk）。
 * tsv/embedding 等派生列由 SQL 侧维护，不映射。
 */
@TableName("kb_document")
public class KbDocumentEntity {

    @TableId
    private String docId;
    private String title;
    private Integer version;
    private Integer chunkCount;
    private LocalDateTime ingestedAt;
    private String status;

    public String getDocId() { return docId; }
    public void setDocId(String docId) { this.docId = docId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public Integer getVersion() { return version; }
    public void setVersion(Integer version) { this.version = version; }
    public Integer getChunkCount() { return chunkCount; }
    public void setChunkCount(Integer chunkCount) { this.chunkCount = chunkCount; }
    public LocalDateTime getIngestedAt() { return ingestedAt; }
    public void setIngestedAt(LocalDateTime ingestedAt) { this.ingestedAt = ingestedAt; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
}
