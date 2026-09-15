package com.hiox.server.api.vo;

import java.util.List;

/**
 * Wiki 页面列表项 VO。
 */
public record WikiPageItemVO(
        /** 页面 ID */
        long pageId,
        /** 库内唯一短链（index / docId / entity-{hash}） */
        String slug,
        /** 页面标题 */
        String title,
        /** 页面类型：SUMMARY / ENTITY / INDEX */
        String pageType,
        /** 概念分类（实体词条的 LLM 聚类归属；其余为空） */
        String category,
        /** 来源文档 ID（索引页为 null） */
        String docId,
        /** 页面版本号（生成/编辑次数） */
        int version,
        /** 最近更新时间（yyyy-MM-ddTHH:mm:ss，空为未生成） */
        String updatedAt,
        /** 反链数量（指向本页的页面数） */
        long backlinks,
        /** 出链列表（本页引用的其他页面） */
        List<WikiLinkVO> outgoing) {
}
