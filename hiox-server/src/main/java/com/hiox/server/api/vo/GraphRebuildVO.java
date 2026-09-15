package com.hiox.server.api.vo;

/**
 * 重建入队结果 VO。
 */
public record GraphRebuildVO(
        /** 本次重置/入队的文档数 */
        int queued) {
}
