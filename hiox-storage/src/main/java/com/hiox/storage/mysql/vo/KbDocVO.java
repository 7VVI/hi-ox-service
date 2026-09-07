package com.hiox.storage.mysql.vo;

/** 知识库文档行 VO（含文档级切片策略、归档元数据与异步摄取任务态）。 */
public record KbDocVO(
        String docId,
        String title,
        String fileName,
        String mime,
        String ossKey,
        Long fileSize,
        int chunks,
        String sliceMode,
        String status,
        Integer retryCount,
        String ingestedAt) {
}
