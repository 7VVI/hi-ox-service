package com.hiox.server.service.wiki;

import com.hiox.storage.mysql.entity.KbWikiPageEntity;

/**
 * Wiki 百科生成服务接口（参考 WeKnora wiki_ingest）：文档摄取后 LLM 自动生成互链百科页。
 *
 * <p>页面构成：每文档摘要页（slug=docId）+ 实体词条页（复用图谱实体，带概念分类，
 * slug=entity-{hash}，图谱不可用则跳过）+ 库级索引页（slug=index，程序生成）。
 * 生成后全库 linkify 并重算出链；页面正文向量镜像到 Milvus kb_wiki 供语义检索。</p>
 */
public interface WikiGenerateService {

    /**
     * 为一个文档生成 Wiki 页（摘要页 + 实体词条页），随后做库级索引页与互链刷新。
     *
     * @param includeEntityPages 图谱可用时生成实体词条（false = 仅摘要页）
     * @return 本文档生成的页面数
     * @throws Exception 摘要页生成失败（由 Worker 记失败重试）
     */
    int generateForDoc(com.hiox.storage.mysql.entity.KbDocumentEntity doc,
                       boolean includeEntityPages) throws Exception;

    /**
     * 库级刷新：重建索引页（程序生成）→ 全库 linkify（标题/别名 → [[slug]]）→
     * 重算出链 → 变更页面同步 Milvus 向量镜像。
     */
    void refreshIndexAndLinks(String libraryId);

    /** 手工编辑后重算互链并镜像（供 Console 服务复用）。 */
    void afterManualEdit(String libraryId, KbWikiPageEntity page);

    /** 页面删除（MySQL + 向量镜像）。 */
    void deletePage(KbWikiPageEntity page);
}
