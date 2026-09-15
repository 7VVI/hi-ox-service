package com.hiox.server.api.vo;

import java.util.List;

/**
 * Wiki 页面详情 VO：正文 + 溯源 + 链入链出。
 */
public record WikiPageDetailVO(
        /** 页面 ID */
        long pageId,
        /** 库内唯一短链 */
        String slug,
        /** 页面标题 */
        String title,
        /** 页面类型：SUMMARY / ENTITY / INDEX */
        String pageType,
        /** 概念分类（实体词条才有） */
        String category,
        /** 来源文档 ID（索引页为 null） */
        String docId,
        /** Markdown 正文（[[slug]] 为互链语法） */
        String content,
        /** 别名列表（互链匹配用） */
        List<String> aliases,
        /** 页面版本号 */
        int version,
        /** 最近更新时间 */
        String updatedAt,
        /** 溯源引用（内容出处切片） */
        List<WikiSourceRefVO> sourceRefs,
        /** 链入列表（指向本页的页面） */
        List<WikiLinkVO> backlinks,
        /** 链出列表（本页引用的页面） */
        List<WikiLinkVO> outgoing) {
}
