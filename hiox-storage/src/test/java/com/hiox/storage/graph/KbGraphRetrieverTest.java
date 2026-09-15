package com.hiox.storage.graph;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 图谱检索器切词单测（不触网）。 */
class KbGraphRetrieverTest {

    @Test
    void tokenizesLatinAndCjk() {
        List<String> keys = KbGraphRetriever.tokenize("HT-2000 全站仪怎么校准");
        assertTrue(keys.contains("ht"));
        assertTrue(keys.contains("2000"));
        assertTrue(keys.contains("全站") || keys.contains("站仪"));
        assertTrue(keys.size() <= 8);
    }

    @Test
    void singleCharSegmentsDropped() {
        List<String> keys = KbGraphRetriever.tokenize("图 A1 的 精 度");
        // 单字拉丁/CJK 段（噪声）不参与匹配
        assertTrue(keys.stream().noneMatch(k -> k.length() < 2));
    }

    @Test
    void capsAtEightKeywords() {
        StringBuilder q = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            q.append("词组").append(i);
        }
        assertEquals(8, KbGraphRetriever.tokenize(q.toString()).size());
    }

    @Test
    void blankQueryIsEmpty() {
        assertTrue(KbGraphRetriever.tokenize(null).isEmpty());
        assertTrue(KbGraphRetriever.tokenize("  ").isEmpty());
    }
}
