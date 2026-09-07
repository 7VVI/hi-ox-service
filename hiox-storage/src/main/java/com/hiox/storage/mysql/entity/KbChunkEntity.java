package com.hiox.storage.mysql.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * kb_chunk 行实体（chunk_id AUTO_INCREMENT 主键；关键词召回由 content 列 FULLTEXT(ngram) 索引承担；向量在 Milvus）。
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
