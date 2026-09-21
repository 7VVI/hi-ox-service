package com.hiox.server.api.vo;

import java.util.List;

/**
 * 知识库统计 VO（/admin/api/kb/stats）。
 *
 * @param totalChunks 知识库分块总数
 * @param documents   各文档分块数明细（按文档维度聚合）
 */
public record KbStatsVO(int totalChunks, List<DocChunkCount> documents) {

    /**
     * 单文档分块数条目。
     *
     * @param docId  文档 ID
     * @param chunks 该文档的分块数量
     */
    public record DocChunkCount(String docId, int chunks) {
    }
}
