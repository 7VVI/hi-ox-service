package com.hiox.server.service.graph.impl;

import com.hiox.common.Json;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.api.vo.GraphEntityDetailVO;
import com.hiox.server.api.vo.GraphOntologySuggestVO;
import com.hiox.server.api.vo.GraphOntologyVO;
import com.hiox.server.api.vo.GraphRebuildVO;
import com.hiox.server.service.graph.ConsoleGraphService;
import com.hiox.server.service.graph.GraphExtractService;
import com.hiox.server.service.graph.Ontology;
import com.hiox.storage.graph.Neo4jGraphStore;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import com.hiox.storage.mysql.mapper.KbChunkMapper;
import com.hiox.storage.mysql.mapper.KbDocumentMapper;
import com.hiox.storage.mysql.vo.KbChunkItemVO;
import com.hiox.storage.mysql.vo.KbDocVO;
import com.hiox.storage.mysql.vo.KbLibraryVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 知识图谱后台服务实现。
 */
@Service
public class ConsoleGraphServiceImpl implements ConsoleGraphService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleGraphServiceImpl.class);
    private static final int FULL_GRAPH_NODE_LIMIT = 300;
    private static final int DETAIL_CHUNK_LIMIT = 10;

    private final ConsoleQueryMapper consoleQuery;
    private final KbDocumentMapper kbDocuments;
    private final KbChunkMapper kbChunks;
    private final Neo4jGraphStore graphStore;
    private final GraphExtractService extractService;

    public ConsoleGraphServiceImpl(ConsoleQueryMapper consoleQuery, KbDocumentMapper kbDocuments,
                                   KbChunkMapper kbChunks, Neo4jGraphStore graphStore,
                                   GraphExtractService extractService) {
        this.consoleQuery = consoleQuery;
        this.kbDocuments = kbDocuments;
        this.kbChunks = kbChunks;
        this.graphStore = graphStore;
        this.extractService = extractService;
    }

    // ------------------------------------------------------------- 本体

    @Override
    public GraphOntologyVO ontologyInfo(String libraryId) {
        KbLibraryVO lib = requireLibrary(libraryId);
        boolean configured = Ontology.configured(lib.ontology());
        Ontology ontology = configured ? Ontology.parse(lib.ontology()) : Ontology.defaultOntology();
        return new GraphOntologyVO(
                lib.graphEnabled() == 1,
                lib.wikiEnabled() == 1,
                graphStore.available(),
                !configured,
                !configured,
                toDef(ontology),
                Ontology.presets().stream()
                        .map(p -> new GraphOntologyVO.PresetVO(p.id(), p.name(), p.description(),
                                toDef(p.ontology())))
                        .toList());
    }

    @Override
    public GraphOntologyVO saveOntology(String libraryId, String ontologyJson) {
        KbLibraryVO lib = requireLibrary(libraryId);
        // 先做 JSON 合法性校验（Ontology.parse 对损坏输入静默回退默认，保存前必须显式拒绝）
        String normalized;
        if (ontologyJson == null || ontologyJson.isBlank()) {
            normalized = "{}";
        } else {
            try {
                Json.MAPPER.readTree(ontologyJson);
            } catch (Exception bad) {
                throw new ConsoleException("本体 JSON 解析失败：" + bad.getMessage(), 400);
            }
            normalized = Ontology.parse(ontologyJson).toJson();
        }
        try {
            consoleQuery.upsertLibrary(libraryId, lib.name(), lib.description(), lib.embedModel(),
                    lib.sliceMode(), lib.sliceConfig(), lib.enabled(),
                    lib.graphEnabled(), lib.wikiEnabled(), normalized);
        } catch (Exception e) {
            throw new ConsoleException("本体保存失败：" + e.getMessage(), 500);
        }
        return ontologyInfo(libraryId);
    }

    @Override
    public GraphOntologySuggestVO suggestOntology(String libraryId) {
        requireLibrary(libraryId);
        List<String> samples = new ArrayList<>();
        try {
            List<KbDocVO> docs = consoleQuery.selectLibraryDocuments(libraryId);
            outer:
            for (KbDocVO doc : docs) {
                for (KbChunkItemVO chunk : kbChunks.selectByDocument(doc.docId(), "", 3, 0)) {
                    samples.add(chunk.content());
                    if (samples.size() >= 10) {
                        break outer;
                    }
                }
            }
        } catch (Exception e) {
            throw new ConsoleException("采样库内切片失败：" + e.getMessage(), 500);
        }
        if (samples.isEmpty()) {
            throw new ConsoleException("库内暂无文档切片，请先上传文档", 400);
        }
        try {
            return new GraphOntologySuggestVO(extractService.suggestOntology(samples));
        } catch (ConsoleException ce) {
            throw ce;
        } catch (Exception e) {
            log.warn("[graph-console] 本体建议失败: {}", e.toString());
            throw new ConsoleException("本体建议生成失败（模型调用异常），请稍后重试", 500);
        }
    }

    // ------------------------------------------------------------- 重建

    @Override
    public GraphRebuildVO rebuild(String libraryId, String docId) {
        KbLibraryVO lib = requireLibrary(libraryId);
        // 显式重建 = 用户要求构建该库图谱：库开关关闭时自动开启。
        // 否则新入队的 PENDING 任务会被 Worker 的「仅处理已开启图谱的库」条件永久跳过（任务卡死）
        if (lib.graphEnabled() == 0) {
            try {
                consoleQuery.upsertLibrary(libraryId, lib.name(), lib.description(), lib.embedModel(),
                        lib.sliceMode(), lib.sliceConfig(), lib.enabled(), 1, lib.wikiEnabled(),
                        lib.ontology());
                log.info("[graph-console] 库 {} 图谱开关由重建操作自动开启", libraryId);
            } catch (Exception e) {
                throw new ConsoleException("图谱开关开启失败：" + e.getMessage(), 500);
            }
        }
        int queued;
        if (docId == null || docId.isBlank()) {
            queued = kbDocuments.enqueueGraphForLibrary(libraryId);
        } else {
            queued = kbDocuments.resetGraphQueue(docId);
        }
        return new GraphRebuildVO(queued);
    }

    // ------------------------------------------------------------- 图谱查询

    @Override
    public Neo4jGraphStore.GraphStats stats(String libraryId) {
        requireLibrary(libraryId);
        requireNeo4j();
        try {
            return graphStore.stats(libraryId);
        } catch (Exception e) {
            throw new ConsoleException("图谱统计查询失败：" + e.getMessage(), 500);
        }
    }

    @Override
    public Neo4jGraphStore.GraphFull fullGraph(String libraryId, Integer limit) {
        requireLibrary(libraryId);
        requireNeo4j();
        try {
            return graphStore.fullGraph(libraryId,
                    limit == null || limit <= 0 ? FULL_GRAPH_NODE_LIMIT : Math.min(limit, 500));
        } catch (Exception e) {
            throw new ConsoleException("图谱查询失败：" + e.getMessage(), 500);
        }
    }

    @Override
    public GraphEntityDetailVO entityDetail(String libraryId, String elementId) {
        requireLibrary(libraryId);
        requireNeo4j();
        Neo4jGraphStore.EntityDetail detail;
        try {
            detail = graphStore.entityDetail(elementId);
        } catch (Exception e) {
            throw new ConsoleException("实体查询失败：" + e.getMessage(), 500);
        }
        if (detail == null) {
            throw ConsoleException.notFound("实体");
        }
        // 关系视图
        List<GraphEntityDetailVO.RelationVO> relations = detail.relations().stream()
                .map(r -> new GraphEntityDetailVO.RelationVO(r.sourceName(), r.targetName(),
                        r.type(), r.description()))
                .toList();
        // 来源切片原文（截断展示；失效 chunk id 自然跳过）
        List<Long> ids = detail.chunks().stream()
                .map(c -> {
                    try {
                        return Long.parseLong(c);
                    } catch (NumberFormatException bad) {
                        return null;
                    }
                })
                .filter(c -> c != null)
                .limit(DETAIL_CHUNK_LIMIT)
                .toList();
        List<GraphEntityDetailVO.SourceChunkVO> sources = new ArrayList<>();
        if (!ids.isEmpty()) {
            try {
                for (var row : kbChunks.selectByIds(ids)) {
                    String content = row.getContent() == null ? "" : row.getContent();
                    sources.add(new GraphEntityDetailVO.SourceChunkVO(
                            row.getDocumentId() == null ? "" : row.getDocumentId(),
                            row.getPageNo() == null ? 0 : row.getPageNo(),
                            content.length() > 300 ? content.substring(0, 300) : content));
                }
            } catch (Exception ignoreLookup) {
                // 切片回查失败只影响详情展示
            }
        }
        return new GraphEntityDetailVO(detail.elementId(), detail.name(), detail.type(),
                detail.description(), detail.docIds(), relations, sources);
    }

    // ------------------------------------------------------------- internals

    /** Ontology → 前端 VO（Ontology 访问器无 get 前缀不能直接序列化，显式转换）。 */
    private static GraphOntologyVO.Def toDef(Ontology ontology) {
        List<GraphOntologyVO.EntityTypeVO> entityTypes = ontology.entityTypes().stream()
                .map(t -> new GraphOntologyVO.EntityTypeVO(t.name(), t.description(),
                        t.properties().stream()
                                .map(p -> new GraphOntologyVO.PropertyVO(p.name(), p.description()))
                                .toList()))
                .toList();
        List<GraphOntologyVO.RelationTypeVO> relationTypes = ontology.relationTypes().stream()
                .map(t -> new GraphOntologyVO.RelationTypeVO(t.name(), t.description(),
                        t.source(), t.target()))
                .toList();
        return new GraphOntologyVO.Def(entityTypes, relationTypes);
    }

    private KbLibraryVO requireLibrary(String libraryId) {
        KbLibraryVO lib = consoleQuery.selectLibrary(libraryId);
        if (lib == null) {
            throw ConsoleException.notFound("知识库");
        }
        return lib;
    }

    private void requireNeo4j() {
        if (!graphStore.available()) {
            throw new ConsoleException("Neo4j 未连接：请先启动图数据库并开启 hiox.graph.enabled", 503);
        }
    }
}
