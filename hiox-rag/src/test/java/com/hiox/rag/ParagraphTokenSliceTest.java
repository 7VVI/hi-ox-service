package com.hiox.rag;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「按 Token+段落」切片策略单测：聚合 / 预算 / 句子切分 / 重叠 / 标题优先断块 / 页码 / 小尾巴合并。
 */
class ParagraphTokenSliceTest {

    private static final String D = "doc-test";

    /** 生成 n 个段落（空行分隔），每段约 tokensEach 个中文字（中文 1 字≈1 token）。 */
    private static String paragraphs(int count, int tokensEach, String prefix) {
        var sb = new StringBuilder();
        for (int i = 1; i <= count; i++) {
            sb.append(prefix).append("段").append(i).append("：");
            for (int j = 0; j < tokensEach - 5; j++) {
                sb.append('内');
            }
            sb.append("\n\n");
        }
        return sb.toString();
    }

    @Test
    void smallParagraphsMergeTowardTarget() {
        // 30 段 × ~28 token ≈ 840 token：合并成 2 块（而非 30 个碎块），每块不超 max
        String text = paragraphs(30, 30, "");
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", text, Map.of("overlap", 0));
        assertTrue(chunks.size() <= 3, "小段应合并，块数=" + chunks.size());
        assertTrue(chunks.size() >= 2, "总量超 max 应至少 2 块，块数=" + chunks.size());
        for (Chunk c : chunks) {
            assertTrue(SliceChunker.estimateTokens(c.text()) <= 660, "块不得显著超过 max");
        }
        // 单段不超预算时绝不碎块化
        List<Chunk> few = SliceChunker.byParagraphToken(D, "t", paragraphs(10, 30, ""), Map.of("overlap", 0));
        assertEquals(1, few.size(), "10 段约 280 token 应聚合为 1 块");
    }

    @Test
    void numberedLinesDoNotFragment() {
        // 旧策略痛点：编号行被当标题边界 → 每行一个碎块；新策略应聚合
        var sb = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            sb.append(i).append(". 步骤说明，每条几十个字。补充细节说明文字，保证段落有一定体量。\n\n");
        }
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", sb.toString(), Map.of("overlap", 0));
        assertTrue(chunks.size() <= 2, "编号行不应逐行碎块化，块数=" + chunks.size());
    }

    @Test
    void longParagraphSplitsAtSentenceBoundary() {
        // 单段 1500 token（超 max 600），应按句子边界切成多片，无一片显著超 max
        var para = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            para.append("这是一句完整的测试句子，用于验证超长段落的切分行为。");
        }
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", para.toString(), Map.of("overlap", 0));
        assertTrue(chunks.size() >= 2);
        for (Chunk c : chunks) {
            int est = SliceChunker.estimateTokens(c.text());
            assertTrue(est <= 700, "句子切分后单片不得超 max 太多: " + est);
        }
    }

    @Test
    void overlapCarriesTailIntoNextChunk() {
        String text = paragraphs(30, 30, ""); // 900 token → 至少 2 块
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", text, Map.of("overlap", 80));
        assertTrue(chunks.size() >= 2);
        // 第二块开头应包含第一块结尾的片段（重叠生效）
        String head = chunks.get(1).text();
        String[] linesOfFirst = chunks.get(0).text().split("\n");
        String lastPara = linesOfFirst[linesOfFirst.length - 1];
        assertTrue(head.contains(lastPara.substring(Math.max(0, lastPara.length() - 10))),
                "下一块开头应携带上一块尾部重叠");
    }

    @Test
    void tinyTailMergesIntoLastChunk() {
        // 15 段 × 30 = 450：第一块装满后剩余一小段（< min 60）应并入上一块
        String text = paragraphs(15, 30, "");
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", text, Map.of("overlap", 0));
        assertFalse(chunks.isEmpty());
        // 最后一块不应是 <min 的孤立碎块（除非整篇只有一块）
        Chunk last = chunks.get(chunks.size() - 1);
        assertTrue(chunks.size() == 1 || SliceChunker.estimateTokens(last.text()) >= 60,
                "结尾小尾巴应并入上一块");
    }

    @Test
    void pageMarkersAnchorChunkPage() {
        // 26 段 ≈ 700 token/页：每页必然各自成块，页码锚点应正确传递
        String text = "[page:1]\n\n" + paragraphs(26, 30, "") + "[page:5]\n\n" + paragraphs(26, 30, "");
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", text, Map.of("overlap", 0));
        assertTrue(chunks.size() >= 2);
        assertEquals(1, chunks.get(0).pageNo());
        assertEquals(5, chunks.get(chunks.size() - 1).pageNo());
    }

    @Test
    void pageAnchorHoldsEvenWithOverlap() {
        // 回归：重叠种子不算块首——块页码必须取首个真实片段所在页，而非沿袭上一块
        String text = "[page:1]\n\n" + paragraphs(26, 30, "") + "[page:9]\n\n" + paragraphs(26, 30, "");
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", text, Map.of()); // 默认 overlap 80
        assertTrue(chunks.size() >= 2);
        assertEquals(1, chunks.get(0).pageNo());
        assertEquals(9, chunks.get(chunks.size() - 1).pageNo(), "带重叠时页码锚点不得被种子带偏");
    }

    @Test
    void tokenEstimationMixedText() {
        // 中文 1:1、拉丁约 4:1
        assertEquals(6, SliceChunker.estimateTokens("正好六个汉字"));
        int mixed = SliceChunker.estimateTokens("六个中文字 plus eight ascii words here");
        assertTrue(mixed >= 10 && mixed <= 14, "混合估算应接近: " + mixed);
    }

    @Test
    void emptyAndBlankInputs() {
        assertTrue(SliceChunker.byParagraphToken(D, "t", "", Map.of()).isEmpty());
        assertTrue(SliceChunker.byParagraphToken(D, "t", "   \n\n  ", Map.of()).isEmpty());
        // 单短段 → 单块
        List<Chunk> one = SliceChunker.byParagraphToken(D, "t", "只有一句话。", Map.of());
        assertEquals(1, one.size());
    }

    @Test
    void autoRoutesToParagraphTokenForNonTabular() {
        // AUTO 非表格 → 按 Token+段落（分块结果与显式 PARAGRAPH_TOKEN 一致）
        String text = paragraphs(20, 30, "");
        List<Chunk> viaAuto = SliceChunker.slice(D, "t", text, SliceMode.AUTO, Map.of("overlap", 0));
        List<Chunk> viaExplicit = SliceChunker.slice(D, "t", text, SliceMode.PARAGRAPH_TOKEN, Map.of("overlap", 0));
        assertEquals(viaExplicit.size(), viaAuto.size());
        assertEquals(viaExplicit.get(0).text(), viaAuto.get(0).text());
    }
}
