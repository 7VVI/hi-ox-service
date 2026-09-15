package com.hiox.server.api.vo;

import java.util.List;

/**
 * 图谱实体下钻详情 VO。
 */
public record GraphEntityDetailVO(
        /** Neo4j 节点 elementId */
        String elementId,
        /** 实体名称 */
        String name,
        /** 实体类型（本体约束内的分类名） */
        String type,
        /** 实体一句话描述 */
        String description,
        /** 贡献该实体的来源文档 ID 列表 */
        List<String> docIds,
        /** 一跳关系列表 */
        List<RelationVO> relations,
        /** 来源切片原文（截断展示） */
        List<SourceChunkVO> sources) {

    /**
     * 关系视图（已还原为 source → target 方向）。
     */
    public record RelationVO(
            /** 源实体名 */
            String sourceName,
            /** 目标实体名 */
            String targetName,
            /** 关系类型（本体关系名） */
            String type,
            /** 关系描述 */
            String description) {
    }

    /**
     * 来源切片。
     */
    public record SourceChunkVO(
            /** 所属文档 ID */
            String docId,
            /** 页码（无页码为 0） */
            int pageNo,
            /** 切片原文（截断） */
            String content) {
    }
}
