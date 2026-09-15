package com.hiox.server.api.console;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import com.hiox.server.api.vo.GraphEntityDetailVO;
import com.hiox.server.api.vo.GraphOntologySaveReqVO;
import com.hiox.server.api.vo.GraphOntologySuggestVO;
import com.hiox.server.api.vo.GraphOntologyVO;
import com.hiox.server.api.vo.GraphRebuildReqVO;
import com.hiox.server.api.vo.GraphRebuildVO;
import com.hiox.server.service.graph.ConsoleGraphService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 知识图谱接口（挂在工作台知识库域下）：本体查看/保存/AI 建议、
 * 图谱重建入队、图谱可视化（stats/full）与实体下钻。
 */
@RestController
@RequestMapping("/admin/api/kb/libraries/{libraryId}")
public class ConsoleKbGraphController {

    private final ConsoleGraphService graphService;

    public ConsoleKbGraphController(ConsoleGraphService graphService) {
        this.graphService = graphService;
    }

    /** 本体页信息：图谱/Wiki 开关 + Neo4j 健康 + 本体定义。 */
    @GetMapping("/ontology")
    public Result<GraphOntologyVO> ontology(@PathVariable String libraryId) {
        return ResponseHelper.ok(graphService.ontologyInfo(libraryId));
    }

    /** 保存本体。 */
    @PutMapping("/ontology")
    public Result<GraphOntologyVO> saveOntology(@PathVariable String libraryId,
                                                @RequestBody GraphOntologySaveReqVO req) {
        return ResponseHelper.ok(graphService.saveOntology(libraryId, req.ontology()));
    }

    /** AI 本体建议（采样库内切片，LLM 推举草案；不落库）。 */
    @PostMapping("/ontology/suggest")
    public Result<GraphOntologySuggestVO> suggestOntology(@PathVariable String libraryId) {
        return ResponseHelper.ok(graphService.suggestOntology(libraryId));
    }

    /** 重建图谱抽取（body 可选 {docId}；缺省 = 库内全部 READY 文档重新入队）。 */
    @PostMapping("/graph/rebuild")
    public Result<GraphRebuildVO> rebuild(@PathVariable String libraryId,
                                          @RequestBody(required = false) GraphRebuildReqVO req) {
        return ResponseHelper.ok(graphService.rebuild(libraryId, req == null ? null : req.docId()));
    }

    /** 图谱统计：节点/关系总数 + 实体类型分布。 */
    @GetMapping("/graph/stats")
    public Result<com.hiox.storage.graph.Neo4jGraphStore.GraphStats> stats(@PathVariable String libraryId) {
        return ResponseHelper.ok(graphService.stats(libraryId));
    }

    /** 图谱全量（可视化）：按度数取前 limit 个节点与其间的边。 */
    @GetMapping("/graph/full")
    public Result<com.hiox.storage.graph.Neo4jGraphStore.GraphFull> fullGraph(
            @PathVariable String libraryId,
            @RequestParam(defaultValue = "300") Integer limit) {
        return ResponseHelper.ok(graphService.fullGraph(libraryId, limit));
    }

    /** 实体下钻：属性 + 一跳关系 + 来源切片。 */
    @GetMapping("/graph/entity/{elementId}")
    public Result<GraphEntityDetailVO> entity(@PathVariable String libraryId,
                                              @PathVariable String elementId) {
        return ResponseHelper.ok(graphService.entityDetail(libraryId, elementId));
    }
}
