package com.hiox.storage.mysql.vo;

/**
 * 知识库文档行 VO（含文档级切片策略、归档元数据与异步摄取/图谱/Wiki 任务态）。
 * 图谱/Wiki 列由 ConsoleQueryMapper SQL 供齐（record 按名构造器映射要求全分量覆盖）。
 */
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
        String ingestedAt,
        String graphStatus,
        String graphError,
        String wikiStatus,
        String wikiError) {
}
