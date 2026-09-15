package com.hiox.server.api.vo;

/**
 * Wiki 重建请求 VO。
 */
public record WikiRebuildReqVO(
        /** 目标文档 ID（为空 = 库内全部 READY 文档重新入队） */
        String docId) {
}
