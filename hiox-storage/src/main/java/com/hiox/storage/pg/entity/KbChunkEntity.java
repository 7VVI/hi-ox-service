package com.hiox.storage.pg.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * kb_chunk 行实体（chunk_id 自增主键；tsv/embedding 派生列由 SQL 侧维护，不映射）。
 */
@TableName("kb_chunk")
public class KbChunkEntity {

    @TableId
    private Long chunkId;
    private String documentId;
    private String title;
    private Integer pageNo;
    private String content;

    public Long getChunkId() { return chunkId; }
    public void setChunkId(Long chunkId) { this.chunkId = chunkId; }
    public String getDocumentId() { return documentId; }
    public void setDocumentId(String documentId) { this.documentId = documentId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public Integer getPageNo() { return pageNo; }
    public void setPageNo(Integer pageNo) { this.pageNo = pageNo; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
}
