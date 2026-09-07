package com.hiox.storage.mysql.vo;

/** 控制台概览 VO：会话/FAQ/知识库规模。 */
public record ConsoleOverviewVO(
        int conversations,
        boolean faqAvailable,
        long faqCount,
        int kbChunks,
        int kbDocuments) {
}
