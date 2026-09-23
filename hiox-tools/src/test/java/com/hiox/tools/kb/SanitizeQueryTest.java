package com.hiox.tools.kb;

import org.junit.jupiter.api.Test;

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
        assertEquals(80, out.length());
    }

    @Test
    void allFilteredFallsBackToFirstSegment() {
        // 全部段被过滤时保留首段（避免空查询）
        String out = KnowledgeSearchTool.sanitizeQuery("产品型号 | SKU | 保修政策", "clickhouse");
        assertEquals("产品型号", out);
    }
}
