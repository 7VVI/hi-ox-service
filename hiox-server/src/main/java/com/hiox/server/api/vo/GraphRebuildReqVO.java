package com.hiox.server.api.vo;

/**
 * 图谱/Wiki 重建请求 VO。
 */
public record GraphRebuildReqVO(
        /** 目标文档 ID（为空 = 库内全部 READY 文档重新入队） */
        String docId) {
}
