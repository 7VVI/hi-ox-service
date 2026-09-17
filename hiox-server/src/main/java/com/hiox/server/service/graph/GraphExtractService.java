package com.hiox.server.service.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.common.Json;
import com.hiox.storage.graph.Neo4jGraphStore;
import com.hiox.storage.mysql.entity.KbDocumentEntity;
import com.hiox.storage.mysql.vo.KbChunkItemVO;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识图谱抽取服务（参考 WeKnora ChunkExtractService）：单文档「切片 → LLM 抽实体关系 → 本体校验 → 写图」。
 *
 * <p>每个切片一次 LLM 调用（本体约束注入 prompt，输出严格 JSON）；解析容错（剥代码围栏、
 * 截取首尾括号、支持对象/数组两种形态、解析失败重试一次）；校验丢坏不丢好：
 * 未知实体类型丢弃、未知关系类型丢弃、关系端点缺失时按关系声明类型补建、自环丢弃。
 * 全部三元组一次 MERGE 写入 Neo4j（实体按 库+名称 去重累积出处）。</p>
 *
 * <p>解析/校验为协议级静态机制（{@link #parseGraph} / {@link #validate} / {@link #buildPrompt}），
 * 供实现与单测复用。</p>
 */
public interface GraphExtractService {

    /** 抽取协议常量：实体名/描述/切片文本的截断上限。 */
    int MAX_ENTITY_NAME = 64;
    int MAX_DESC = 200;
    int MAX_CHUNK_CHARS = 2400;

    /**
     * 抽取一个文档的图谱并写入 Neo4j。
     *
     * @param ontology 库级本体；null = 未配置 → 按文档内容自动识别内置模板
     * @return 合并的三元组数量
     * @throws Exception LLM 全部失败 / Neo4j 不可用（由 Worker 记失败重试）
     */
    int extractDocument(KbDocumentEntity doc, Ontology ontology) throws Exception;

    /**
     * 从样例文本推举本体草案（参考 WeKnora fabri-tag/fabri-text）：
     * 不落库，返回 JSON 串供前端编辑确认。失败抛异常由 Controller 转 ConsoleException。
     */
    String suggestOntology(List<String> sampleTexts) throws Exception;

    // ------------------------------------------------------------- 解析/校验机制（协议级静态）

    /** 组装本体约束 + 文本的用户消息（供单测断言关键约束存在）。 */
    static String buildPrompt(Ontology ontology, KbChunkItemVO chunk) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 实体类型\n");
        if (ontology.entityTyped()) {
            for (Ontology.EntityType t : ontology.entityTypes()) {
                sb.append("- ").append(t.name());
                if (!t.description().isBlank()) {
                    sb.append("：").append(t.description());
                }
                if (!t.properties().isEmpty()) {
                    sb.append("（属性：").append(t.properties().stream()
                            .map(p -> p.name() + (p.description().isBlank() ? "" : "——" + p.description()))
                            .reduce((a, b) -> a + "；" + b).orElse("")).append("）");
                }
                sb.append('\n');
            }
        } else {
            sb.append("- 不限定类型，按文本语义给出简短类型名\n");
        }
        sb.append("\n## 关系类型\n");
        if (ontology.relationTypes().isEmpty()) {
            sb.append("- 不限定类型，按语义给出简短关系名\n");
        } else {
            for (Ontology.RelationType t : ontology.relationTypes()) {
                sb.append("- ").append(t.name());
                if (!t.source().isBlank() && !t.target().isBlank()) {
                    sb.append("（").append(t.source()).append(" → ").append(t.target()).append("）");
                }
                if (!t.description().isBlank()) {
                    sb.append("：").append(t.description());
                }
                sb.append('\n');
            }
        }
        sb.append("\n## 输出格式\n");
        sb.append("{\"entities\":[{\"name\":\"实体名\",\"type\":\"实体类型\",")
                .append("\"description\":\"一句话描述\"}],")
                .append("\"relations\":[{\"source\":\"实体名\",\"target\":\"实体名\",")
                .append("\"type\":\"关系类型\",\"description\":\"一句话说明\"}]}\n");
        sb.append("\n## 文本（").append(chunk.title() == null ? "" : chunk.title());
        if (chunk.pageNo() != null && chunk.pageNo() > 0) {
            sb.append(" 第 ").append(chunk.pageNo()).append(" 页");
        }
        sb.append("）\n").append(clamp(chunk.content(), MAX_CHUNK_CHARS));
        return sb.toString();
    }

    /**
     * 容错解析 LLM 输出：剥代码围栏 → 截取首尾花括号（对象形态）或方括号（数组形态）→
     * 解析失败返回 null（由调用方重试）。
     */
    static ParsedGraph parseGraph(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = stripFences(raw);
        // 对象形态（主格式）
        int objStart = text.indexOf('{');
        int objEnd = text.lastIndexOf('}');
        if (objStart >= 0 && objEnd > objStart) {
            try {
                JsonNode root = Json.MAPPER.readTree(text.substring(objStart, objEnd + 1));
                List<EntityOut> entities = new ArrayList<>();
                List<RelOut> relations = new ArrayList<>();
                readEntityList(root.get("entities"), entities);
                readRelationList(root.get("relations"), relations);
                // 有些模型把实体/关系混在数组里（{"graph":[...]}）：兜底扫描
                if (entities.isEmpty() && relations.isEmpty()) {
                    var iter = root.fields();
                    while (iter.hasNext()) {
                        var field = iter.next();
                        if (field.getValue().isArray()) {
                            readMixed(field.getValue(), entities, relations);
                        }
                    }
                }
                if (!entities.isEmpty() || !relations.isEmpty()) {
                    return new ParsedGraph(entities, relations);
                }
                return new ParsedGraph(List.of(), List.of()); // 合法空结果
            } catch (Exception ignoreObjectShape) {
                // 落到数组形态再试
            }
        }
        // 数组形态（混合条目）
        int arrStart = text.indexOf('[');
        int arrEnd = text.lastIndexOf(']');
        if (arrStart >= 0 && arrEnd > arrStart) {
            try {
                JsonNode arr = Json.MAPPER.readTree(text.substring(arrStart, arrEnd + 1));
                List<EntityOut> entities = new ArrayList<>();
                List<RelOut> relations = new ArrayList<>();
                readMixed(arr, entities, relations);
                return new ParsedGraph(entities, relations);
            } catch (Exception brokenJson) {
                return null;
            }
        }
        return null;
    }

    /** 剥 Markdown 代码围栏与前后说明文字的常见包裹形态。 */
    static String stripFences(String raw) {
        String t = raw.strip();
        if (t.startsWith("```")) {
            int firstBreak = t.indexOf('\n');
            t = firstBreak > 0 ? t.substring(firstBreak + 1) : t.substring(3);
            int lastFence = t.lastIndexOf("```");
            if (lastFence >= 0) {
                t = t.substring(0, lastFence);
            }
        }
        return t.strip();
    }

    /**
     * 按本体过滤与修复：未知实体类型丢弃（本体约束时）、未知关系类型丢弃、
     * 端点缺失按关系声明的 source/target 类型补建、自环丢弃、重名实体合并。
     */
    static List<Neo4jGraphStore.GraphTriple> validate(ParsedGraph parsed, Ontology ontology, String chunkId) {
        Map<String, EntityOut> entities = new LinkedHashMap<>();
        for (EntityOut e : parsed.entities()) {
            String name = norm(e.name());
            if (name.isEmpty() || name.length() > MAX_ENTITY_NAME) {
                continue;
            }
            String type = norm(e.type());
            if (ontology.entityTyped()) {
                Ontology.EntityType known = ontology.entityType(type);
                if (known == null) {
                    continue; // 本体约束下未知类型直接丢
                }
                type = known.name();
            } else if (type.length() > 32) {
                type = type.substring(0, 32);
            }
            entities.putIfAbsent(entityKey(name, type), new EntityOut(name, type, clamp(e.description(), MAX_DESC)));
        }
        List<Neo4jGraphStore.GraphTriple> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (RelOut r : parsed.relations()) {
            String source = norm(r.source());
            String target = norm(r.target());
            String relType = norm(r.type());
            if (source.isEmpty() || target.isEmpty() || source.equals(target)) {
                continue;
            }
            Ontology.RelationType knownRel = ontology.relationTypes().isEmpty()
                    ? new Ontology.RelationType(relType, "", "", "") : ontology.relationType(relType);
            if (knownRel == null) {
                continue; // 本体约束下未知关系类型丢弃
            }
            EntityOut s = resolveEndpoint(entities, source, knownRel.source(), ontology);
            EntityOut t = resolveEndpoint(entities, target, knownRel.target(), ontology);
            if (s == null || t == null || norm(s.name()).equals(norm(t.name()))) {
                continue;
            }
            String key = norm(s.name()) + "\u0001" + norm(t.name()) + "\u0001" + knownRel.name();
            if (seen.add(key)) {
                out.add(new Neo4jGraphStore.GraphTriple(s.name(), s.type(), s.description(),
                        t.name(), t.type(), t.description(), knownRel.name(),
                        clamp(r.description(), MAX_DESC), chunkId));
            }
        }
        return out;
    }

    // ------------------------------------------------------------- 解析产物类型

    record EntityOut(String name, String type, String description) {
    }

    record RelOut(String source, String target, String type, String description) {
    }

    record ParsedGraph(List<EntityOut> entities, List<RelOut> relations) {
    }

    // ------------------------------------------------------------- 内部工具（接口私有）

    private static String clamp(String s, int max) {
        String t = s == null ? "" : s.strip();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private static void readEntityList(JsonNode arr, List<EntityOut> out) {
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode n : arr) {
            String name = text(n.get("name"));
            if (name != null) {
                out.add(new EntityOut(name, orEmpty(n.get("type")), orEmpty(n.get("description"))));
            }
        }
    }

    private static void readRelationList(JsonNode arr, List<RelOut> out) {
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode n : arr) {
            String source = text(n.get("source"));
            String target = text(n.get("target"));
            if (source != null && target != null) {
                out.add(new RelOut(source, target, orEmpty(n.get("type")), orEmpty(n.get("description"))));
            }
        }
    }

    /** 混合数组兜底：含 name+type 视为实体，含 source+target 视为关系。 */
    private static void readMixed(JsonNode arr, List<EntityOut> entities, List<RelOut> relations) {
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode n : arr) {
            String source = text(n.get("source"));
            String target = text(n.get("target"));
            if (source != null && target != null) {
                relations.add(new RelOut(source, target, orEmpty(n.get("type")), orEmpty(n.get("description"))));
                continue;
            }
            String name = text(n.get("name"));
            if (name != null) {
                entities.add(new EntityOut(name, orEmpty(n.get("type")), orEmpty(n.get("description"))));
            }
        }
    }

    private static String text(JsonNode n) {
        if (n == null || n.isNull()) {
            return null;
        }
        String s = n.asText("").trim();
        return s.isEmpty() ? null : s;
    }

    private static String orEmpty(JsonNode n) {
        String s = text(n);
        return s == null ? "" : s;
    }

    /** 端点解析：已抽取实体直接用；缺失时若关系声明了端点类型则按该类型补建（WeKnora rebuildGraph 思路）。 */
    private static EntityOut resolveEndpoint(Map<String, EntityOut> entities, String name,
                                             String declaredType, Ontology ontology) {
        for (EntityOut e : entities.values()) {
            if (norm(e.name()).equals(name)) {
                return e;
            }
        }
        if (declaredType == null || declaredType.isBlank()) {
            return null;
        }
        Ontology.EntityType known = ontology.entityType(declaredType);
        if (ontology.entityTyped() && known == null) {
            return null;
        }
        EntityOut created = new EntityOut(name, declaredType, "");
        entities.put(entityKey(name, declaredType), created);
        return created;
    }

    private static String entityKey(String name, String type) {
        return norm(name) + "\u0001" + norm(type);
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim();
    }
}
