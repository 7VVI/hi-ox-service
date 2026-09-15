package com.hiox.server.service.graph;

import com.hiox.server.api.vo.GraphEntityDetailVO;
import com.hiox.server.api.vo.GraphOntologySuggestVO;
import com.hiox.server.api.vo.GraphOntologyVO;
import com.hiox.server.api.vo.GraphRebuildVO;
import com.hiox.storage.graph.Neo4jGraphStore;

/**
 * 知识图谱后台服务接口：本体查看/保存/AI 建议、重建入队、图谱可视化与实体下钻。
 * Neo4j 不可用时读接口报友好错误，写接口（本体/重建）不依赖 Neo4j 可正常操作。
 */
public interface ConsoleGraphService {

    /** 本体页信息：开关 + Neo4j 健康 + 本体定义（解析后返回，损坏回退默认）。 */
    GraphOntologyVO ontologyInfo(String libraryId);

    /** 保存本体（库其他字段保持现值）；返回保存后的解析结果供前端回显校验。 */
    GraphOntologyVO saveOntology(String libraryId, String ontologyJson);

    /** AI 本体建议：采样库内文档切片 → LLM 推举草案（不落库）。 */
    GraphOntologySuggestVO suggestOntology(String libraryId);

    /** 重建图谱抽取任务：docId 为空 = 库内全部 READY 文档重新入队。 */
    GraphRebuildVO rebuild(String libraryId, String docId);

    /** 库级图谱统计（节点/关系总数 + 实体类型分布）。 */
    Neo4jGraphStore.GraphStats stats(String libraryId);

    /** 库级全图（可视化用）：按度数取前 nodeLimit 个节点与其间的边。 */
    Neo4jGraphStore.GraphFull fullGraph(String libraryId, Integer limit);

    /** 实体下钻：属性 + 一跳关系 + 来源切片原文。 */
    GraphEntityDetailVO entityDetail(String libraryId, String elementId);
}
