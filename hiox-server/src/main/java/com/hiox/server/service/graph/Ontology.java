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

    // ------------------------------------------------------------- 内置本体模板

    /** 内置模板：id 稳定供前端引用；未配置本体的库按文档内容自动识别套用其一。 */
    public record Preset(String id, String name, String description, Ontology ontology) {
    }

    /** 全部内置模板（顺序即展示顺序；通用领域优先展示）。 */
    public static List<Preset> presets() {
        return List.of(
                new Preset("general", "通用领域", "不对接特定领域时的首选模板（人物/组织/事件等，对齐 WeKnora 默认本体）", generalOntology()),
                new Preset("tech", "技术文档", "技术文章/软件/数据库/系统运维类内容（对齐 WeKnora 通用技术抽取）", techOntology()),
                new Preset("surveying", "测绘设备", "公司产品手册/操作规程/售后文档", surveyingOntology()),
                new Preset("aftersales", "售后支持", "保修政策/维修流程/客服工单类文档", aftersalesOntology()));
    }

    /**
     * 库本体是否已显式配置（空/空白/{} 视为未配置 → 抽取时按文档内容自动识别模板）。
     */
    public static boolean configured(String json) {
        return json != null && !json.isBlank() && !json.strip().equals("{}");
    }

    /** 旧语义兼容：未配置时的展示默认值（编辑器回显用；实际抽取走自动识别）。 */
    public static Ontology defaultOntology() {
        return generalOntology();
    }

    /**
     * 按文档采样内容自动识别模板（通用领域优先策略）：
     * <ul>
     *   <li>关键词计分（单词命中封顶 3 次防刷分）；</li>
     *   <li>只有当领域信号足够强（最高分 ≥ 5）且明显领先第二名（≥ 2 分）才选领域模板；</li>
     *   <li>信号弱 / 多领域混杂时一律回落通用领域模板——宁可通用，不猜错领域。</li>
     * </ul>
     * 纯函数、不调 LLM，抽取链路零额外成本。
     */
    public static Preset detectPreset(String sample) {
        String text = sample == null ? "" : sample.toLowerCase();
        if (text.isEmpty()) {
            return GENERAL;
        }
        Preset best = null;
        int bestScore = 0;
        int secondScore = 0;
        for (Preset p : presets()) {
            if (p.id().equals("general")) {
                continue; // 通用模板只作兜底，不参与计分
            }
            int score = 0;
            for (String kw : KEYWORDS.get(p.id())) {
                int from = 0, hits = 0;
                while (hits < 3) {
                    int at = text.indexOf(kw, from);
                    if (at < 0) {
                        break;
                    }
                    hits++;
                    from = at + kw.length();
                }
                score += hits;
            }
            if (score > bestScore) {
                secondScore = bestScore;
                bestScore = score;
                best = p;
            } else if (score > secondScore) {
                secondScore = score;
            }
        }
        boolean strongAndLeading = bestScore >= 5 && bestScore - secondScore >= 2;
        return strongAndLeading && best != null ? best : GENERAL;
    }

    private static final Preset GENERAL = new Preset("general", "通用领域",
            "不对接特定领域时的首选模板", generalOntology());

    /** 各模板识别关键词（小写匹配；中文关键词天然小写）。 */
    private static final Map<String, List<String>> KEYWORDS = Map.of(
            "tech", List.of("数据库", "服务器", "部署", "配置", "api", "接口", "sql", "查询", "内存",
                    "cpu", "版本", "客户端", "服务端", "框架", "中间件", "缓存", "索引", "请求", "响应",
                    "日志", "字段", "代码", "函数", "编译", "docker", "linux", "http", "json", "算法",
                    "线程", "性能", "集群", "节点", "表结构"),
            "surveying", List.of("全站仪", "rtk", "测绘", "无人机", "cors", "接收机", "gnss", "gps",
                    "坐标", "放样", "水准仪", "航测", "三维激光", "棱镜", "测量", "基座", "对中", "整平"),
            "aftersales", List.of("保修", "售后", "维修", "退换", "质保", "客服", "工单", "报修",
                    "配件更换", "服务热线", "保修期", "三包", "寄修"));

    /**
     * 技术文档本体（对齐 WeKnora graph_extraction 模板的类型广度，适配技术文章/软件/数据库文档）。
     */
    public static Ontology techOntology() {
        return new Ontology(
                List.of(
                        new EntityType("技术", "具体的技术/框架/数据库/协议/系统（如 ClickHouse、Redis、HTTP）",
                                List.of(new PropertyDef("版本", "涉及的技术版本"))),
                        new EntityType("组件", "系统的组成模块：服务、中间件、库、表、函数等", List.of()),
                        new EntityType("配置项", "可设置参数（配置文件键、系统参数、环境变量）",
                                List.of(new PropertyDef("默认值", "参数默认取值"))),
                        new EntityType("接口", "API、命令、SQL 语句等人机交互入口", List.of()),
                        new EntityType("操作步骤", "完成任务的流程或规程（部署、排查、调优步骤）", List.of()),
                        new EntityType("故障现象", "运行异常表现（超时、OOM、查询缓慢等）", List.of()),
                        new EntityType("错误信息", "报错文本或错误码", List.of()),
                        new EntityType("性能指标", "量化指标（QPS、延迟、内存占用、命中率等）", List.of()),
                        new EntityType("工具", "辅助软件或命令行工具", List.of()),
                        new EntityType("概念", "领域内的抽象名词/机制解释（事务、副本、分片等）", List.of())),
                List.of(
                        new RelationType("包含", "技术/系统由组件构成", "技术", "组件"),
                        new RelationType("依赖", "组件或技术依赖另一技术/组件", "组件", "技术"),
                        new RelationType("配置为", "组件/技术的配置项取值", "组件", "配置项"),
                        new RelationType("使用", "步骤/工具调用某接口或工具", "操作步骤", "接口"),
                        new RelationType("引发", "配置或组件异常引发故障", "组件", "故障现象"),
                        new RelationType("排查方法", "故障对应的排查步骤", "故障现象", "操作步骤"),
                        new RelationType("报错", "故障对应的错误信息", "故障现象", "错误信息"),
                        new RelationType("影响指标", "配置/故障影响的性能指标", "配置项", "性能指标"),
                        new RelationType("优化", "性能指标的优化手段", "性能指标", "操作步骤"),
                        new RelationType("解释", "概念对某技术/机制的说明", "概念", "技术"),
                        new RelationType("替代", "技术间的替代关系", "技术", "技术")));
    }

    /**
     * 测绘仪器领域本体：面向产品手册/操作规程/售后文档。
     */
    public static Ontology surveyingOntology() {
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

    /**
     * 售后支持本体：保修政策/维修流程/客服话术类文档。
     */
    public static Ontology aftersalesOntology() {
        return new Ontology(
                List.of(
                        new EntityType("产品", "涉及售后政策的产品或产品线",
                                List.of(new PropertyDef("型号", "产品型号"))),
                        new EntityType("部件", "可更换的配件", List.of()),
                        new EntityType("故障现象", "用户报修的异常表现", List.of()),
                        new EntityType("操作步骤", "报修/维修/退换的处理流程", List.of()),
                        new EntityType("保修政策", "质保条款（期限、范围、例外）", List.of()),
                        new EntityType("费用标准", "保外维修/配件的费用规则", List.of()),
                        new EntityType("渠道", "受理入口（热线、公众号、门店、寄修地址）", List.of())),
                List.of(
                        new RelationType("适用政策", "产品适用的保修政策", "产品", "保修政策"),
                        new RelationType("引发", "故障导致的维修需求", "故障现象", "操作步骤"),
                        new RelationType("需更换", "故障需更换的配件", "故障现象", "部件"),
                        new RelationType("涉及费用", "操作/配件的费用标准", "部件", "费用标准"),
                        new RelationType("受理渠道", "流程的受理渠道", "操作步骤", "渠道"),
                        new RelationType("例外", "政策不适用的情形", "保修政策", "故障现象")));
    }

    /**
     * 通用领域本体（WeKnora 默认模板的中文对应）：不知道文档领域时的兜底。
     */
    public static Ontology generalOntology() {
        return new Ontology(
                List.of(
                        new EntityType("人物", "真实或虚构的人", List.of()),
                        new EntityType("组织", "公司、机构、团队、项目组", List.of()),
                        new EntityType("地点", "地理位置或场所", List.of()),
                        new EntityType("产品", "实体商品或软件产品", List.of()),
                        new EntityType("事件", "发生的事情（会议、发布、事故）", List.of()),
                        new EntityType("时间", "日期/时间点/周期", List.of()),
                        new EntityType("概念", "抽象名词、机制、理论", List.of()),
                        new EntityType("资源", "文档、数据、链接等可引用物", List.of()),
                        new EntityType("操作", "可执行的动作或流程", List.of())),
                List.of(
                        new RelationType("属于", "成员归属组织/类别", "人物", "组织"),
                        new RelationType("创建", "人物/组织创建作品或事件", "人物", "事件"),
                        new RelationType("位于", "组织/事件/产品位于某地", "组织", "地点"),
                        new RelationType("参与", "人物/组织参与事件", "人物", "事件"),
                        new RelationType("使用", "人物/组织使用产品/资源", "人物", "产品"),
                        new RelationType("发生于", "事件发生的时间", "事件", "时间"),
                        new RelationType("解释", "概念解释产品/事件", "概念", "产品"),
                        new RelationType("相关", "松散的关联关系", "概念", "概念")));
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
