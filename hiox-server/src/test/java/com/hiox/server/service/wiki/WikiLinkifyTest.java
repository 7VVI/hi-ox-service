package com.hiox.server.service.wiki;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wiki 互链工具单测。 */
class WikiLinkifyTest {

    private static WikiLinkify.PageRef ref(String slug, String title, String... aliases) {
        return new WikiLinkify.PageRef(0L, slug, title, List.of(aliases));
    }

    @Test
    void linksFirstOccurrenceOnly() {
        String out = WikiLinkify.link(
                "HT-2000 是一款无人机。HT-2000 支持航测。",
                List.of(ref("doc-1", "HT-2000")));
        assertEquals("[[doc-1]] 是一款无人机。HT-2000 支持航测。", out);
    }

    @Test
    void longestNameWins() {
        String out = WikiLinkify.link("RTK 接收机与 RTK 对比。", List.of(
                ref("e-a", "RTK"),
                ref("e-b", "RTK 接收机")));
        // 长词「RTK 接收机」先链接（长度降序），剩余「RTK」因每词条只链接一次语义由各自计数控制
        assertTrue(out.startsWith("[[e-b]]"));
    }

    @Test
    void skipsExistingLinksAndAliasesMatch() {
        String content = "参见 [[doc-1]]。该机支持 RTK。";
        String out = WikiLinkify.link(content, List.of(
                ref("doc-1", "HT-2000"),
                ref("e-r", "接收机", "RTK")));
        // [[doc-1]] 内部不再处理；RTK 作为别名被链接
        assertTrue(out.contains("[[doc-1]]"));
        assertTrue(out.contains("[[e-rtk]]") || out.contains("[[e-r]]"));
    }

    @Test
    void latinCaseInsensitiveMatch() {
        String out = WikiLinkify.link("使用 rtk 功能", List.of(ref("e-r", "RTK")));
        // 原文小写 rtk 命中别名 RTK（忽略大小写），链接保留 slug
        assertTrue(out.contains("[[e-r]]"));
    }

    @Test
    void extractLinksDeduplicates() {
        List<String> links = WikiLinkify.extractLinks(
                "A [[x]] 与 [[y]]，再看 [[x]]。");
        assertEquals(List.of("x", "y"), links);
    }

    @Test
    void emptyInputsAreNoop() {
        assertEquals("", WikiLinkify.link("", List.of(ref("s", "t"))));
        assertEquals("正文", WikiLinkify.link("正文", List.of()));
    }

    @Test
    void fencedCodeBlocksAreNeverLinked() {
        String content = "示例：\n```sql\nselect query, memory_usage from system.query_log\n```\n完毕";
        String out = WikiLinkify.link(content, List.of(ref("e-q", "query"), ref("e-m", "memory_usage")));
        // 代码块内实体名不得被改写为互链（破坏 SQL 示例），块外文本正常互链
        assertTrue(out.contains("```sql\nselect query, memory_usage from system.query_log\n```"),
                "代码块必须原样保留: " + out);
        assertTrue(out.contains("示例："), "围栏外文本保留");
    }

    @Test
    void inlineCodeIsNeverLinked() {
        String out = WikiLinkify.link("字段 `query` 表示查询文本。", List.of(ref("e-q", "query")));
        assertEquals("字段 `query` 表示查询文本。", out);
    }
}
