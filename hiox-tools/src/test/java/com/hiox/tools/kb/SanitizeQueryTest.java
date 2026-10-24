package com.hiox.tools.kb;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 检索词清洗：管道拆段、问句丢弃、臆测段过滤、限长。 */
class SanitizeQueryTest {

    @Test
    void pipesSplitAndIrrelevantSegmentsDropped() {
        // 用户只说 clickhouse：「是中海达的什么产品或软件？」（问句段）与
        //「产品型号」「SKU」「保修政策」（零交集臆测段）都应被过滤
        String out = KnowledgeSearchTool.sanitizeQuery(
                "ClickHouse | 是中海达的什么产品或软件？| 产品型号 | SKU | 保修政策", "clickhouse");
        assertEquals("ClickHouse", out);
    }

    @Test
    void relevantSegmentsKept() {
        // 零交集臆测段（CORAS）丢弃；改写段（后台服务日志，原话为"系统服务日志"）
        // 按 bigram 命中率 ≥60% 保留——与实现的改写容忍语义一致
        String out = KnowledgeSearchTool.sanitizeQuery(
                "CORAS | 系统 | 服务器 | 后台服务日志 | 数据库日志 | 堆积",
                "后台数据库/服务程序端（服务器上的系统服务日志或数据库日志堆积）");
        assertEquals("系统 服务器 后台服务日志 数据库日志 堆积", out);
    }

    @Test
    void noUserTextFallsBackToFormatCleaning() {
        // 无基准（首轮/history 空）：只做格式清洗，问句段丢弃、其余保留
        String out = KnowledgeSearchTool.sanitizeQuery(
                "ClickHouse | 是中海达的什么产品或软件？| 产品型号", "");
        assertFalse(out.contains("？"));
        assertTrue(out.contains("ClickHouse"));
    }

    @Test
    void singleSegmentQuestionMarkStripped() {
        assertEquals("查询日志", KnowledgeSearchTool.sanitizeQuery("「查询日志？」", "查询"));
    }

    @Test
    void longQueryTruncated() {
        String out = KnowledgeSearchTool.sanitizeQuery("a".repeat(120), "");
        // 兼容入口按空格拼接，单段截断 40 字符
        assertEquals(40, out.length());
    }

    @Test
    void allFilteredFallsBackToFirstSegment() {
        // 全部段被过滤时保留首段（避免空查询）
        String out = KnowledgeSearchTool.sanitizeQuery("产品型号 | SKU | 保修政策", "clickhouse");
        assertEquals("产品型号", out);
    }

    // ------------------------------------------------------- 去重归一化

    @Test
    void dedupNormalizationIgnoresCaseAndWhitespace() {
        assertEquals(KnowledgeSearchTool.normalizeForDedup("ClickHouse Parts"),
                KnowledgeSearchTool.normalizeForDedup("clickhouse  parts"));
        assertEquals("clickhouseparts", KnowledgeSearchTool.normalizeForDedup("Click House\nParts"));
        assertEquals("", KnowledgeSearchTool.normalizeForDedup(null));
    }

    // ------------------------------------------------------- 段级清洗与自动改写

    @Test
    void sanitizeSegmentsReturnsSegmentList() {
        var segs = KnowledgeSearchTool.sanitizeSegments(
                "ClickHouse | 是中海达的什么产品或软件？| 产品型号 | SKU | 保修政策", "clickhouse");
        assertEquals(List.of("ClickHouse"), segs);
    }

    @Test
    void sanitizeSegmentsKeepsRelevantAndDropsIrrelevant() {
        var segs = KnowledgeSearchTool.sanitizeSegments(
                "CORAS | 系统 | 服务器 | 后台服务日志 | 数据库日志 | 堆积",
                "后台数据库/服务程序端（服务器上的系统服务日志或数据库日志堆积）");
        assertEquals(List.of("系统", "服务器", "后台服务日志", "数据库日志", "堆积"), segs);
    }

    @Test
    void deriveAlternativeFindsUncoveredPhrase() {
        // 已检索过「数据库日志」「堆积」，用户原话中「服务程序端」尚未覆盖 → 改写命中
        String alt = KnowledgeSearchTool.deriveAlternativeQuery(
                "后台数据库/服务程序端（服务器上的系统服务日志或数据库日志堆积）",
                List.of("数据库日志", "堆积"));
        assertTrue(alt.contains("服务程序端") || alt.contains("服务器"), "应提取未覆盖短语: " + alt);
    }

    @Test
    void deriveAlternativeEmptyWhenAllCovered() {
        String alt = KnowledgeSearchTool.deriveAlternativeQuery(
                "数据库日志堆积", List.of("数据库日志", "堆积"));
        assertEquals("", alt);
    }

    @Test
    void deriveAlternativeEmptyWithoutUserText() {
        assertEquals("", KnowledgeSearchTool.deriveAlternativeQuery(null, List.of("随便")));
    }

    // ------------------------------------------------------- 主题级覆盖（同主题变体拦截）

    @Test
    void topicVariantsCoveredByPrefixAndSubstring() {
        // 用户实测痛点：查过「无人船电池」后，模型又发「无人船电池提示词」「无人船提示词」
        var searched = List.of("无人船电池");
        assertTrue(KnowledgeSearchTool.segmentCovered("无人船电池提示词", searched),
                "超集变体（含已查段）应判重复");
        assertTrue(KnowledgeSearchTool.segmentCovered("无人船提示词", searched),
                "同前缀变体（共享「无人船」）应判重复");
        assertTrue(KnowledgeSearchTool.segmentCovered("无人船", searched), "子串应判重复");
        assertFalse(KnowledgeSearchTool.segmentCovered("电池状态检查", searched),
                "无主题交集的不同词不应误拦");
        assertFalse(KnowledgeSearchTool.segmentCovered("推进器缠绕", searched),
                "另一主题不应误拦");
    }

    @Test
    void topicCoverageByGramOverlap() {
        // 词序重叠变体：gram 重叠 ≥60% 判重复
        assertTrue(KnowledgeSearchTool.segmentCovered("电池 无人船", List.of("无人船电池")));
        assertFalse(KnowledgeSearchTool.segmentCovered("电台功率设置", List.of("无人船电池")));
    }

    @Test
    void shortPrefixNotTreatedAsDuplicate() {
        // 无子串关系且共享前缀 <3 字的词不判重：查过「电池」再查「电台功率」应放行；
        // 注意「电池维修」含「电池」是子串关系，按口径应判重（同一批证据的子集查询）
        assertFalse(KnowledgeSearchTool.segmentCovered("电台功率", List.of("电池")));
        assertTrue(KnowledgeSearchTool.segmentCovered("电池维修", List.of("电池")),
                "子串变体（更精确的同词根查询）按口径应判重");
    }
}
