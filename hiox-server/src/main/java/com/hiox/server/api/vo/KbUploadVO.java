package com.hiox.server.api.vo;

/** 知识库文档上传结果 VO。sliceMode 为实际生效的切片策略。 */
public record KbUploadVO(String docId, String title, int chunks,
                         String sliceMode, String archivedOssKey) {
}
