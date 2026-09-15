package com.hiox.storage.mysql.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * kb_wiki_page 行实体：Wiki 百科页（LLM 自动生成 + 手工可编辑）。
 * MySQL 是文本事实源；检索用向量镜像在 Milvus kb_wiki 集合。
 * 互链语法 [[slug]] 存于 content，出链 slug 列表冗余在 links 供反链统计。
 */
@TableName("kb_wiki_page")
public class KbWikiPageEntity {

    @TableId
    private Long pageId;
    private String libraryId;
    /** 来源文档（索引页/库级页为 null）。 */
    @TableField("doc_id")
    private String docId;
    /** 库内唯一短链：index / doc-{docId} / entity-{hash}。 */
    private String slug;
    private String title;
    /** SUMMARY / ENTITY / INDEX。 */
    @TableField("page_type")
    private String pageType;
    /** 概念分类（LLM 聚类归属，树视图按此分组；摘要/索引页为空）。 */
    private String category;
    /** Markdown 正文（互链语法 [[slug]]）。 */
    private String content;
    /** 别名 JSON 数组（实体等价叫法，供 linkify 匹配）。 */
    private String aliases;
    /** 溯源 JSON 数组：[{docId,title,pageNo,snippet}]。 */
    @TableField("source_refs")
    private String sourceRefs;
    /** 出链 slug 列表 JSON。 */
    private String links;
    /** 自动生成/手工编辑次数。 */
    private Integer version;
    private String status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getPageId() { return pageId; }
    public void setPageId(Long pageId) { this.pageId = pageId; }
    public String getLibraryId() { return libraryId; }
    public void setLibraryId(String libraryId) { this.libraryId = libraryId; }
    public String getDocId() { return docId; }
    public void setDocId(String docId) { this.docId = docId; }
    public String getSlug() { return slug; }
    public void setSlug(String slug) { this.slug = slug; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getPageType() { return pageType; }
    public void setPageType(String pageType) { this.pageType = pageType; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public String getAliases() { return aliases; }
    public void setAliases(String aliases) { this.aliases = aliases; }
    public String getSourceRefs() { return sourceRefs; }
    public void setSourceRefs(String sourceRefs) { this.sourceRefs = sourceRefs; }
    public String getLinks() { return links; }
    public void setLinks(String links) { this.links = links; }
    public Integer getVersion() { return version; }
    public void setVersion(Integer version) { this.version = version; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
