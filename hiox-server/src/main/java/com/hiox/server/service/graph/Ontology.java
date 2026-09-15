package com.hiox.server.service.graph;

import com.hiox.common.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 库级本体（Ontology）：知识图谱抽取的类型约束，存 kb_library.ontology JSON 列。
 *
 * <p>结构（参考 WeKnora ExtractConfig 并强化为显式本体）：
 * <pre>{@code
 * {
 *   "entityTypes":   [{"name":"产品","description":"...","properties":[{"name":"型号","description":"..."}]}],
 *   "relationTypes": [{"name":"包含","description":"...","source":"产品","target":"部件"}]
 * }
 * }</pre>
 * 关系类型的 source/target 是软约束：抽取时 LLM 违反则按声明类型补建端点实体，
 * 前端编辑器用它校验。entityTypes 为空时退化为自由抽取（不限类型）。</p>
 */
public final class Ontology {

    private final List<EntityType> entityTypes;
    private final List<RelationType> relationTypes;

    public Ontology(List<EntityType> entityTypes, List<RelationType> relationTypes) {
        this.entityTypes = entityTypes == null ? List.of() : List.copyOf(entityTypes);
        this.relationTypes = relationTypes == null ? List.of() : List.copyOf(relationTypes);
    }

    // ------------------------------------------------------------- 访问

    public List<EntityType> entityTypes() {
        return entityTypes;
    }

    public List<RelationType> relationTypes() {
        return relationTypes;
    }

    public EntityType entityType(String name) {
        if (name == null) {
            return null;
        }
        return entityTypes.stream().filter(t -> t.name().equals(name.trim())).findFirst().orElse(null);
    }

    public RelationType relationType(String name) {
        if (name == null) {
            return null;
        }
        return relationTypes.stream().filter(t -> t.name().equals(name.trim())).findFirst().orElse(null);
    }

    /** 实体类型是否受约束（非空 = 只允许清单内类型）。 */
    public boolean entityTyped() {
        return !entityTypes.isEmpty();
    }

    /** 序列化为 kb_library.ontology 存储 JSON。 */
    public String toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("entityTypes", entityTypes);
        root.put("relationTypes", relationTypes);
        return Json.toJson(root);
    }

    // ------------------------------------------------------------- 解析

    /** 从库配置 JSON 解析；空/损坏返回默认本体。 */
    public static Ontology parse(String json) {
        if (json == null || json.isBlank()) {
            return defaultOntology();
        }
        try {
            Map<?, ?> root = Json.MAPPER.readValue(json, Map.class);
            List<EntityType> types = new ArrayList<>();
            Object ets = root.get("entityTypes");
            if (ets instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m && str(m.get("name")) != null) {
                        types.add(new EntityType(str(m.get("name")), orEmpty(m.get("description")),
                                properties(m.get("properties"))));
                    }
                }
            }
            List<RelationType> rels = new ArrayList<>();
            Object rts = root.get("relationTypes");
            if (rts instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m && str(m.get("name")) != null) {
                        rels.add(new RelationType(str(m.get("name")), orEmpty(m.get("description")),
                                orEmpty(m.get("source")), orEmpty(m.get("target"))));
                    }
                }
            }
            if (types.isEmpty() && rels.isEmpty()) {
                return defaultOntology();
            }
            return new Ontology(types, rels);
        } catch (Exception brokenJson) {
            return defaultOntology();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<PropertyDef> properties(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<PropertyDef> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m && str(m.get("name")) != null) {
                out.add(new PropertyDef(str(m.get("name")), orEmpty(m.get("description"))));
            }
        }
        return out;
    }

    private static String str(Object o) {
        if (o == null) {
            return null;
        }
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String orEmpty(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    // ------------------------------------------------------------- 默认本体

    /**
     * 测绘仪器领域默认本体（库未配置时使用）：面向产品手册/FAQ/售后文档的通用类型集，
     * 足以支撑「参数查询 / 故障排查 / 兼容性」三类高频客服问题。
     */
    public static Ontology defaultOntology() {
        return new Ontology(
                List.of(
                        new EntityType("产品", "公司销售的仪器设备整机（型号级，如 RTK 接收机、全站仪、无人机）",
                                List.of(new PropertyDef("型号", "产品具体型号编号"))),
                        new EntityType("部件", "产品的组成部件或配件（电池、云台、镜头、天线、基座等）", List.of()),
                        new EntityType("故障现象", "设备运行中出现的异常表现（无法开机、信号漂移等）", List.of()),
                        new EntityType("错误代码", "设备或软件显示的编号化错误提示", List.of()),
                        new EntityType("操作步骤", "完成特定任务的操作流程或规程", List.of()),
                        new EntityType("技术参数", "量化的性能指标（续航、精度、抗风等级、工作温度等）", List.of()),
                        new EntityType("适用场景", "产品的典型应用领域或作业环境（航测、 CORS 服务等）", List.of())),
                List.of(
                        new RelationType("包含", "产品由某部件组成", "产品", "部件"),
                        new RelationType("适用于", "产品/部件可用于某场景", "产品", "适用场景"),
                        new RelationType("引发", "部件或操作引发某故障现象", "部件", "故障现象"),
                        new RelationType("排查方法", "故障现象对应的操作步骤", "故障现象", "操作步骤"),
                        new RelationType("参数为", "产品/部件的技术参数取值", "产品", "技术参数"),
                        new RelationType("兼容", "产品/部件间的兼容适配关系", "产品", "产品"),
                        new RelationType("报错", "设备状态对应错误代码", "故障现象", "错误代码")));
    }

    // ------------------------------------------------------------- 结构

    public record PropertyDef(String name, String description) {
    }

    public record EntityType(String name, String description, List<PropertyDef> properties) {
    }

    /** 关系类型；source/target 为空 = 不限定端点实体类型。 */
    public record RelationType(String name, String description, String source, String target) {
    }
}
