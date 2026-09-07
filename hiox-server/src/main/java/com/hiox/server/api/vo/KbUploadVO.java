package com.hiox.server.api.vo;

/** 知识库文档上传结果 VO。sliceMode 为将生效的切片策略；status=PENDING 表示后台异步摄取。 */
public record KbUploadVO(String docId, String title, int chunks,
                         String sliceMode, String archivedOssKey, String status) {
}
