package com.hiox.storage.mysql.vo;

/** 控制台概览 VO：会话/FAQ/知识库规模与向量存储类型。 */
public record ConsoleOverviewVO(
        int conversations,
        boolean faqAvailable,
        long faqCount,
        int kbChunks,
        int kbDocuments,
        String vectorType) {
}
