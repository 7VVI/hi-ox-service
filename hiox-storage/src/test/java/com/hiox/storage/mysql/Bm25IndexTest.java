package com.hiox.storage.mysql;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BM25 内核：bigram 分词、idf 排序、标题加权、启用库过滤与 0~1 校准。 */
class Bm25IndexTest {

    private static final Bm25Index.Doc D1 =
            new Bm25Index.Doc("doc-1", "海鸥测绘无人机操作手册", null,
                    "HT-2000 无人机续航45分钟，支持RTK厘米级定位。日常作业前需校准指南针。");
    private static final Bm25Index.Doc D2 =
            new Bm25Index.Doc("doc-2", "售后政策", 3,
                    "设备自购买之日起享受一年质保，人为损坏不在保修范围内。");
    private static final Bm25Index.Doc D3 =
            new Bm25Index.Doc("doc-3", "旁支文档", null, "完全无关的水文观测内容，聊胜于无。");

    private static Bm25Index index() {
        return new Bm25Index(List.of(D1, D2, D3));
    }

    @Test
    void cjkTextTokenizedAsBigrams() {
        var tokens = Bm25Index.tokenize("续航时间");
        assertEquals(List.of("续航", "航时", "时间"), tokens);
    }

    @Test
    void mixedLatinAndCjkTokenized() {
        assertEquals(List.of("rtk", "定位"), Bm25Index.tokenize("RTK 定位"));
        assertEquals(List.of("海鸥", "鸥测", "测绘", "ht"), Bm25Index.tokenize("海鸥测绘HT"));
    }

    @Test
    void singleCjkCharFallsBackToUnigram() {
        assertEquals(List.of("图"), Bm25Index.tokenize("图"));
    }

    @Test
    void blankQueryReturnsEmpty() {
        assertTrue(index().search("   ", 5, null).isEmpty());
        assertTrue(index().search(null, 5, null).isEmpty());
    }

    @Test
    void exactTermMatchRanksFirst() {
        var hits = index().search("无人机续航多久", 3, null);
        assertEquals("doc-1", hits.get(0).doc().docId());
        // 校准分落在 0~1
        assertTrue(hits.get(0).score() > 0 && hits.get(0).score() <= 1.0);
    }

    @Test
    void titleMatchBeatsBodyMatch() {
        // "售后政策" 同时出现在 doc-2 标题与正文；标题 ×2 使其分数接近上限
        var hits = index().search("售后政策", 3, null);
        assertEquals("doc-2", hits.get(0).doc().docId());
        assertTrue(hits.get(0).score() > 0.5);
    }

    @Test
    void enabledDocFilterExcludesDisabledLibraryDocs() {
        var hits = index().search("无人机续航", 3, id -> !"doc-1".equals(id));
        assertTrue(hits.stream().noneMatch(h -> h.doc().docId().equals("doc-1")));
    }

    @Test
    void unknownTermsReturnEmpty() {
        assertTrue(index().search("外星飞船推进器", 3, null).isEmpty());
    }

    @Test
    void emptyIndexSearchesSafely() {
        assertTrue(Bm25Index.empty().search("无人机", 3, null).isEmpty());
    }
}
