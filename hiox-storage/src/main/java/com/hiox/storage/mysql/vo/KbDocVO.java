package com.hiox.storage.mysql.vo;

/** 知识库文档行 VO（含文档级切片策略与归档元数据）。 */
public record KbDocVO(
        String docId,
        String title,
        String mime,
        String ossKey,
        int chunks,
        String sliceMode,
        String ingestedAt) {
}
