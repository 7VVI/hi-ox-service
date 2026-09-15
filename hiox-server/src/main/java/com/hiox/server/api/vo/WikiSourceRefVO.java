package com.hiox.server.api.vo;

/**
 * Wiki 页面溯源引用 VO：词条内容的原文出处。
 */
public record WikiSourceRefVO(
        /** 来源文档 ID */
        String docId,
        /** 来源文档标题 */
        String title,
        /** 页码（无页码为 0） */
        int pageNo,
        /** 原文片段（截断） */
        String snippet) {
}
