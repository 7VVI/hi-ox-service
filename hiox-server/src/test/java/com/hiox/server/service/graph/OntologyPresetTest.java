package com.hiox.server.service.graph;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内置本体模板与自动识别单测。
 */
class OntologyPresetTest {

    @Test
    void techArticleDetectedAsTechPreset() {
        String sample = """
                ClickHouse 查询诊断：system.query_log 记录已完成的查询，包含内存与 CPU 统计。
                常见配置 max_memory_usage 控制单查询内存，部署时建议调整 max_threads 参数。
                通过 SQL 查询日志表分析慢查询的响应时间与缓存命中率。""";
        Ontology.Preset picked = Ontology.detectPreset(sample);
        assertEquals("tech", picked.id(), "技术文章应识别为技术文档模板");
        // 技术模板须包含技术文章抽取的核心类型
        Set<String> types = new HashSet<>();
        picked.ontology().entityTypes().forEach(t -> types.add(t.name()));
        assertTrue(types.contains("技术") && types.contains("配置项") && types.contains("故障现象"));
    }

    @Test
    void surveyingManualDetectedAsSurveyingPreset() {
        String sample = """
                HT-7000 全站仪操作规程：安装电池后先对中整平，再校准指南针。
                RTK 接收机作业前需完成坐标系统参数设置，连接 CORS 网络服务后开始测量放样。""";
        assertEquals("surveying", Ontology.detectPreset(sample).id());
    }

    @Test
    void aftersalesPolicyDetectedAsAftersalesPreset() {
        String sample = """
                售后服务政策：整机自购买之日起保修一年，保修期内非人为损坏可免费维修。
                超出保修期的维修需支付配件与工时费用，可拨打服务热线或提交工单报修。""";
        assertEquals("aftersales", Ontology.detectPreset(sample).id());
    }

    @Test
    void neutralOrEmptyTextFallsBackToGeneral() {
        assertEquals("general", Ontology.detectPreset("今天天气不错，我们讨论一下季度目标和团队建设。").id());
        assertEquals("general", Ontology.detectPreset("").id());
        assertEquals("general", Ontology.detectPreset(null).id());
    }

    @Test
    void weakSignalsPreferGeneral() {
        // 通用领域优先：领域关键词命中不足（<5）时不猜领域
        assertEquals("general", Ontology.detectPreset("本次会议讨论了产品配置与测量方案的部署安排，客服同事参与。").id());
    }

    @Test
    void ambiguousMixedDomainsPreferGeneral() {
        // 技术与测绘信号都强且接近（差 <2）→ 不猜，回落通用
        String mixed = "数据库部署配置 SQL 查询性能缓存日志优化，以及 RTK 接收机测量放样坐标 CORS 全站仪基座电池校准。";
        assertEquals("general", Ontology.detectPreset(mixed).id());
    }

    @Test
    void generalPresetListedFirst() {
        // 通用领域模板在展示顺序中排第一（优先选择）
        assertEquals("general", Ontology.presets().get(0).id());
    }

    @Test
    void presetsAreCompleteAndWellFormed() {
        List<Ontology.Preset> presets = Ontology.presets();
        assertEquals(4, presets.size());
        Set<String> ids = new HashSet<>();
        for (Ontology.Preset p : presets) {
            assertNotNull(p.id());
            assertNotNull(p.name());
            ids.add(p.id());
            Ontology o = p.ontology();
            assertTrue(o.entityTypes().size() >= 7, p.id() + " 实体类型过少");
            assertTrue(o.relationTypes().size() >= 6, p.id() + " 关系类型过少");
            // 关系端点声明的类型必须存在于实体类型清单（空=不限）
            Set<String> typeNames = new HashSet<>();
            o.entityTypes().forEach(t -> typeNames.add(t.name()));
            for (Ontology.RelationType r : o.relationTypes()) {
                for (String end : new String[]{r.source(), r.target()}) {
                    assertTrue(end.isBlank() || typeNames.contains(end),
                            p.id() + " 关系「" + r.name() + "」端点类型未定义: " + end);
                }
            }
        }
        assertTrue(ids.containsAll(List.of("tech", "surveying", "aftersales", "general")));
    }

    @Test
    void configuredHelperRecognizesUnsetOntology() {
        assertTrue(!Ontology.configured(null));
        assertTrue(!Ontology.configured(""));
        assertTrue(!Ontology.configured("{}"));
        assertTrue(Ontology.configured("{\"entityTypes\":[]}"));
    }
}
