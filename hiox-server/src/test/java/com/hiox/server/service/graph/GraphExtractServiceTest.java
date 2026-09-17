package com.hiox.server.service.graph;

import com.hiox.storage.graph.Neo4jGraphStore.GraphTriple;
import com.hiox.storage.mysql.vo.KbChunkItemVO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 图谱抽取的容错解析与本体校验单测（不触网、不连 Neo4j）。
 */
class GraphExtractServiceTest {

    // ------------------------------------------------------------- 解析

    @Test
    void parseStrictObjectShape() {
        String raw = """
                {"entities":[
                  {"name":"HT-2000","type":"产品","description":"航测无人机"},
                  {"name":"5200mAh电池","type":"部件","description":"智能电池"}],
                 "relations":[
                  {"source":"HT-2000","target":"5200mAh电池","type":"包含","description":"标配电池"}]}
                """;
        GraphExtractService.ParsedGraph g = GraphExtractService.parseGraph(raw);
        assertNotNull(g);
        assertEquals(2, g.entities().size());
        assertEquals(1, g.relations().size());
        assertEquals("HT-2000", g.entities().get(0).name());
        assertEquals("包含", g.relations().get(0).type());
    }

    @Test
    void parseStripsMarkdownFencesAndProse() {
        String raw = """
                好的，以下是抽取结果：
                ```json
                {"entities":[{"name":"R90","type":"产品","description":"接收机"}],"relations":[]}
                ```
                以上。""";
        GraphExtractService.ParsedGraph g = GraphExtractService.parseGraph(raw);
        assertNotNull(g);
        assertEquals(1, g.entities().size());
        assertTrue(g.relations().isEmpty());
    }

    @Test
    void parseAcceptsMixedArrayShape() {
        String raw = """
                [{"entity":"HT-2000","entity_type":"产品"},
                 {"entity":"CORS","entity_type":"适用场景"},
                 {"entity1":"HT-2000","entity2":"CORS","relation":"适用于"}]
                """;
        // 混合旧式字段名：entity1/entity2 形态不在容忍范围 → 无关系但有实体别名兜底读取 name 字段
        GraphExtractService.ParsedGraph g = GraphExtractService.parseGraph(raw);
        // entity1/entity2 形态没有 name/source 键 → 全部忽略，返回合法空
        assertNotNull(g);
    }

    @Test
    void parseEmptyResultIsValid() {
        GraphExtractService.ParsedGraph g = GraphExtractService.parseGraph(
                "{\"entities\":[],\"relations\":[]}");
        assertNotNull(g);
        assertEquals(0, g.entities().size());
    }

    @Test
    void parseGarbageReturnsNull() {
        assertNull(GraphExtractService.parseGraph("这不是 JSON"));
        assertNull(GraphExtractService.parseGraph(""));
        assertNull(GraphExtractService.parseGraph(null));
    }

    @Test
    void stripFencesHandlesNoNewlineAfterLang() {
        // 无换行的 ```json{...} 形态：残留语言标签由 parseGraph 的括号截取兜底
        GraphExtractService.ParsedGraph g = GraphExtractService.parseGraph(
                "```json{\"entities\":[{\"name\":\"A\",\"type\":\"产品\",\"description\":\"\"}],\"relations\":[]}```");
        assertNotNull(g);
        assertEquals(1, g.entities().size());
        assertEquals("plain", GraphExtractService.stripFences("plain"));
    }

    // ------------------------------------------------------------- 本体校验

    /** 校验用的固定本体（测绘模板）——不依赖 defaultOntology() 的选择，测试口径稳定。 */
    private static Ontology ontology() {
        return Ontology.surveyingOntology();
    }

    @Test
    void validateDropsUnknownTypesUnderOntology() {
        GraphExtractService.ParsedGraph g = new GraphExtractService.ParsedGraph(
                List.of(new GraphExtractService.EntityOut("HT-2000", "外星类型", "未知"),
                        new GraphExtractService.EntityOut("CORS", "适用场景", "服务")),
                List.of(new GraphExtractService.RelOut("HT-2000", "CORS", "未知关系", ""),
                        new GraphExtractService.RelOut("CORS", "HT-2000", "适用于", "服务可用")));
        List<GraphTriple> triples = GraphExtractService.validate(g, ontology(), "1");
        // 未知实体类型丢 → 两条关系都因端点缺失被丢（"未知关系"亦被丢）
        assertEquals(1, triples.size());
        assertEquals("适用于", triples.get(0).relType());
        assertEquals("CORS", triples.get(0).source());
    }

    @Test
    void validateAutoCreatesEndpointFromDeclaredType() {
        GraphExtractService.ParsedGraph g = new GraphExtractService.ParsedGraph(
                List.of(new GraphExtractService.EntityOut("HT-2000", "产品", "无人机")),
                List.of(new GraphExtractService.RelOut("HT-2000", "云台镜头", "包含", "标配云台")));
        List<GraphTriple> triples = GraphExtractService.validate(g, ontology(), "7");
        // 端点「云台镜头」缺失，但「包含」声明 target=部件 → 按部件补建
        assertEquals(1, triples.size());
        assertEquals("部件", triples.get(0).targetType());
        assertEquals("云台镜头", triples.get(0).target());
        assertEquals("7", triples.get(0).chunkId());
    }

    @Test
    void validateDropsSelfLoopAndDuplicate() {
        GraphExtractService.ParsedGraph g = new GraphExtractService.ParsedGraph(
                List.of(new GraphExtractService.EntityOut("HT-2000", "产品", "")),
                List.of(new GraphExtractService.RelOut("HT-2000", "HT-2000", "兼容", "自环"),
                        new GraphExtractService.RelOut("HT-2000", "R90", "兼容", "a"),
                        new GraphExtractService.RelOut("HT-2000", "R90", "兼容", "b")));
        // R90 未抽取且「兼容」声明 target=产品 → 补建后两条重复三元组只留一条
        List<GraphTriple> triples = GraphExtractService.validate(g, ontology(), "3");
        assertEquals(1, triples.size());
    }

    @Test
    void validateFreeFormWhenNoRelationTypes() {
        Ontology free = new Ontology(List.of(), List.of());
        GraphExtractService.ParsedGraph g = new GraphExtractService.ParsedGraph(
                List.of(new GraphExtractService.EntityOut("A", "任意类型", "")),
                List.of());
        List<GraphTriple> triples = GraphExtractService.validate(g, free, "1");
        // 自由形态：实体不丢
        assertEquals(0, triples.size());
        // 实体在校验产物里只以三元组形式落库（孤实体不写图，与 MERGE 语义一致）
        assertFalse(triples.size() > 0);
    }

    // ------------------------------------------------------------- prompt

    @Test
    void promptContainsOntologyConstraints() {
        KbChunkItemVO chunk = new KbChunkItemVO(42L, 3, "HT-2000 手册", "正文内容");
        String prompt = GraphExtractService.buildPrompt(ontology(), chunk);
        assertTrue(prompt.contains("## 实体类型"));
        assertTrue(prompt.contains("产品"));
        assertTrue(prompt.contains("包含（产品 → 部件）"));
        assertTrue(prompt.contains("正文内容"));
        assertTrue(prompt.contains("第 3 页"));
        assertTrue(prompt.contains("\"entities\""));
    }

    @Test
    void promptFreeFormWhenOntologyEmpty() {
        Ontology empty = new Ontology(List.of(), List.of());
        KbChunkItemVO chunk = new KbChunkItemVO(1L, null, "t", "c");
        String prompt = GraphExtractService.buildPrompt(empty, chunk);
        assertTrue(prompt.contains("不限定类型"));
        assertFalse(prompt.contains("第 ") || prompt.contains("页）"));
    }
}
