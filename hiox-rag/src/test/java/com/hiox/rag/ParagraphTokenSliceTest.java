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

    // ------------------------------------------------------- 围栏代码块边界保护

    @Test
    void fencedCodeBlockWithCrLfLineEndings() {
        // Windows 文档（CRLF）：围栏抽取不得因行尾 \r 失配，代码块同样保持原子
        String code = "```sql\r\nSELECT query_id, query_duration_ms\r\nFROM system.query_log\r\nWHERE type = 'QueryFinish'\r\n```";
        String text = "先看下面这个示例。\r\n\r\n" + code + "\r\n\r\n如上所示，按条件过滤即可。";
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", text, Map.of());
        Chunk withFence = chunks.stream().filter(c -> c.text().contains("```sql")).findFirst().orElseThrow();
        assertTrue(withFence.text().contains("system.query_log"),
                "CRLF 文档的围栏代码块应被抽取为原子单元（完整进入同一块）");
        assertTrue(withFence.text().lines().filter(l -> l.trim().startsWith("```")).count() == 2,
                "CRLF 文档起始/收尾围栏必须在同一块内");
    }

    // ------------------------------------------------------- 管道表格边界保护

    @Test
    void tableParaStaysIntact() {
        // 预算内的表格整段保留，不被句子切分/空格拼接
        String table = "| 指标 | 说明 | 含义 |\n|---|---|---|\n"
                + "| cpu_usr | 用户态 CPU | 用户态 CPU 时间 |\n| cpu_sys | 内核态 CPU | 内核态 CPU 时间 |\n";
        String text = "下面是常用指标说明。\n\n" + table + "\n\n如上表所示。";
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", text, Map.of());
        Chunk withTable = chunks.stream().filter(c -> c.text().contains("| 指标 |")).findFirst().orElseThrow();
        assertTrue(withTable.text().contains("| cpu_sys | 内核态 CPU | 内核态 CPU 时间 |"),
                "表格所有行应完整保留在同一块内");
        assertEquals(4, withTable.text().lines().filter(l -> l.trim().startsWith("|")).count(),
                "表格行数不得增减");
    }

    @Test
    void oversizedTableSplitsWithHeaderOnEveryPiece() {
        // 超预算表格沿行边界切，每一片都带表头（首行 + 分隔行），行数据完整
        var sb = new StringBuilder("| 指标 | 说明 |\n|---|---|\n");
        for (int i = 0; i < 60; i++) {
            sb.append("| metric_").append(i).append(" | 这是第").append(i)
              .append("个指标的详细说明文字，每个说明都足够长以撑大表格体积 |\n");
        }
        List<String> pieces = SliceChunker.splitTableBlock(sb.toString(), 300);
        assertTrue(pieces.size() >= 2, "超预算表格应切成多片");
        for (String p : pieces) {
            assertTrue(p.startsWith("| 指标 |"), "每一片都必须以表头开始: " + p.substring(0, 20));
            assertTrue(p.contains("|---|"), "每一片都必须带分隔行");
            // 行完整：没有截断一半的行（每行以 | 结尾）
            for (String line : p.split("\n")) {
                assertTrue(line.trim().endsWith("|") || line.trim().startsWith("|"),
                        "表格行不得被截断: " + line);
            }
        }
    }

    @Test
    void overlapSeedSkipsTableLines() {
        // 重叠种子不从表格内部开始（连续 | 行视为表格结构）
        var sb = new StringBuilder();
        for (int i = 0; i < 15; i++) {
            sb.append("这是第").append(i).append("行的说明正文句子，用于重叠测试。").append('\n');
        }
        for (int i = 0; i < 10; i++) {
            sb.append("| col_").append(i).append(" | value_").append(i).append(" |\n");
        }
        String tail = SliceChunker.tailByTokens(sb.toString(), 30);
        assertFalse(tail.contains("| col_"), "种子不得包含表格行: " + tail);
    }

    // ------------------------------------------------------- 公式 / 列表 / 引用 / HTML / 行内保护

    @Test
    void mathBlockStaysAtomic() {
        // 块级公式 $$...$$ 整体原子（预算内不拆）
        String math = "$$\nE = mc^2 + \\sum_{i=1}^{n} \\alpha_i x_i^2\n$$";
        String text = "根据下式计算。\n\n" + math + "\n\n上式即最终结论。";
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", text, Map.of());
        Chunk withMath = chunks.stream().filter(c -> c.text().contains("E = mc^2")).findFirst().orElseThrow();
        assertTrue(withMath.text().strip().endsWith("$$") || withMath.text().contains("$$\nE"),
                "块级公式应完整（起始 $$ 与内容同块）");
    }

    @Test
    void listItemsNeverSplitInHalf() {
        // 超预算列表按 item 切：item（含其缩进延续行）绝不拆开
        var sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            sb.append("- 检查项 ").append(i).append("：这是一个较长的检查步骤说明，")
              .append("覆盖安装、配置、网络、权限、日志等多个方面的完整描述，用于撑大列表体积。\n");
        }
        String para = sb.toString().strip();
        assertTrue(SliceChunker.isListPara(para), "应识别为列表段");
        List<String> pieces = SliceChunker.splitListBlock(para, 200);
        assertTrue(pieces.size() >= 2, "超预算列表应切多片");
        for (String p : pieces) {
            for (String line : p.split("\n")) {
                // 每行要么是完整 item 开头（- 检查项 N：），要么整行完整——不出现半行
                if (line.contains("检查项 ")) {
                    int idx = line.indexOf("检查项 ");
                    String num = line.substring(idx + 4).split("：")[0];
                    assertTrue(num.matches("\\d+"), "item 行应完整: " + line.substring(0, 30));
                }
            }
        }
    }

    @Test
    void quoteBlockKeepsPrefixLines() {
        // 引用块预算内整体保留；行首 > 前缀完整
        String quote = "> 第一条引用内容，说明某个论点的出处。\n> 第二条引用内容，补充另一个视角。\n> 第三条引用内容，总结结论。";
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", "引用如下。\n\n" + quote + "\n\n完毕。", Map.of());
        Chunk withQuote = chunks.stream().filter(c -> c.text().contains(">")).findFirst().orElseThrow();
        assertEquals(3, withQuote.text().lines().filter(l -> l.trim().startsWith(">")).count(),
                "引用行数不得增减");
    }

    @Test
    void htmlTagBlockSplitsOnLineBoundary() {
        // HTML/XML 标签块按行边界切，标签行完整（<summary> 与 </summary> 各自成行）
        var sb = new StringBuilder("<summary>\n");
        for (int i = 0; i < 30; i++) {
            sb.append("<row>").append(i).append("</row> 这是第").append(i).append("行说明文字内容填充\n");
        }
        sb.append("</summary>");
        String para = sb.toString();
        assertTrue(SliceChunker.isHtmlBlockPara(para), "应识别为 HTML 块");
        List<String> pieces = SliceChunker.splitHtmlBlock(para, 150);
        assertTrue(pieces.size() >= 2);
        for (String p : pieces) {
            for (String line : p.split("\n")) {
                if (line.contains("<row>")) {
                    assertTrue(line.trim().endsWith("填充") || line.contains("</row>"),
                            "标签行不得截断: " + line.substring(0, Math.min(40, line.length())));
                }
            }
        }
    }

    @Test
    void hardCutAvoidsInlineAtoms() {
        // 单句超长硬切时，行内代码/链接/公式不被拦腰截断
        var sb = new StringBuilder("这是一句超长的话。");
        for (int i = 0; i < 60; i++) {
            sb.append("补充说明内容第").append(i).append("部分，");
        }
        sb.append("关键代码 `SELECT count() FROM system.parts WHERE active` 不能被切断，");
        sb.append("链接 [官方文档](https://clickhouse.com/docs/zh/sql-reference) 也不能切断，");
        sb.append("公式 $E=mc^2$ 同理。");
        List<String> pieces = SliceChunker.splitBySentence(sb.toString(), 80);
        String joined = String.join("\n", pieces);
        assertTrue(joined.contains("`SELECT count() FROM system.parts WHERE active`"),
                "行内代码应完整");
        assertTrue(joined.contains("[官方文档](https://clickhouse.com/docs/zh/sql-reference)"),
                "链接应完整");
        assertTrue(joined.contains("$E=mc^2$"), "行内公式应完整");
    }

    @Test
    void numberedStepsListIsAggregated() {
        // 编号步骤列表不被逐行碎块化（item 聚合）
        var sb = new StringBuilder();
        for (int i = 1; i <= 12; i++) {
            sb.append(i).append(". 步骤").append(i).append("：执行操作并检查返回结果，确认状态正确；\n");
        }
        String para = sb.toString().strip();
        assertTrue(SliceChunker.isListPara(para), "编号步骤应识别为列表");
        List<String> pieces = SliceChunker.splitListBlock(para, 150);
        assertTrue(pieces.size() <= 4, "步骤应聚合而非逐行碎块，片数=" + pieces.size());
    }

    @Test
    void fencedCodeBlockStaysIntact() {
        // 代码块内部空行不撕开围栏；整块完整进入某个切片（token 预算内不拆）
        String code = "```sql\n-- 慢日志查询示例\n\nSELECT query_id, query_duration_ms, read_rows\n"
                + "FROM system.query_log\nWHERE type = 'QueryFinish'\n  AND event_date >= today() - 7\n"
                + "ORDER BY query_duration_ms DESC\nLIMIT 100\n```";
        String text = "先看下面这个示例。\n\n" + code + "\n\n如上所示，按条件过滤即可。";
        List<Chunk> chunks = SliceChunker.byParagraphToken(D, "t", text, Map.of());
        // 同一块内同时含起始围栏与末行代码 → 围栏没有被内部空行撕开
        assertTrue(chunks.stream().anyMatch(c -> c.text().contains("```sql")
                        && c.text().contains("LIMIT 100")),
                "围栏代码块应完整保留在一个切片内");
        // 起始/收尾围栏在同一个块里（不相邻块各自一半）
        Chunk withFence = chunks.stream().filter(c -> c.text().contains("```sql")).findFirst().orElseThrow();
        assertTrue(withFence.text().lines().filter(l -> l.strip().startsWith("```")).count() == 2,
                "起始与收尾围栏必须在同一块内");
        // 全文围栏标记总数不增减
        int fenceLines = chunks.stream()
                .mapToInt(c -> (int) c.text().lines().filter(l -> l.strip().startsWith("```")).count())
                .sum();
        assertEquals(2, fenceLines, "围栏标记总数不得增减");
    }

    @Test
    void oversizedCodeBlockSplitsAlongLineBoundary() {
        // 超长代码块（> max 600 token）沿行边界切分：每片不显著超预算，围栏不孤立
        var sb = new StringBuilder("```java\n");
        for (int i = 0; i < 60; i++) {
            sb.append("System.out.println(\"line-").append(i)
              .append("\"); // 这是一行用于撑大代码块体积的注释内容每个分片都要保持行完整\n");
        }
        sb.append("```");
        List<String> pieces = SliceChunker.splitCodeBlock(sb.toString(), 600);
        assertTrue(pieces.size() >= 2, "超长代码块应切成多片");
        for (String p : pieces) {
            assertTrue(SliceChunker.estimateTokens(p) <= 660,
                    "每片不得显著超预算: " + SliceChunker.estimateTokens(p));
        }
        assertTrue(pieces.get(0).startsWith("```java"));
        assertTrue(pieces.get(pieces.size() - 1).trim().endsWith("```"));
        assertFalse(pieces.get(pieces.size() - 1).strip().equals("```"), "收尾围栏不得孤立成片");
    }

    @Test
    void proseLinesKeepNewlineJoin() {
        // 多行普通段（列表式短行）超预算切分后按换行拼接，不用空格粘连
        var para = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            para.append("- 第").append(i).append("步：执行操作并确认返回值；核对参数表的内容是否完整；\n");
        }
        List<String> pieces = SliceChunker.splitBySentence(para.toString(), 60);
        assertTrue(pieces.size() >= 2);
        assertTrue(pieces.get(0).contains("\n"), "片段应保留原换行结构");
        assertFalse(pieces.get(0).contains("；- 第"), "行不得被空格拼接粘连");
    }

    @Test
    void overlapTailStartsAtLineBoundary() {
        // 重叠尾部不从句子/行中间开始
        var sb = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            sb.append("这是第").append(i).append("行的完整句子内容，用于验证重叠种子边界。").append('\n');
        }
        String tail = SliceChunker.tailByTokens(sb.toString(), 30);
        assertTrue(tail.startsWith("这是第"), "重叠种子应从行首开始: " + tail.substring(0, Math.min(12, tail.length())));
    }
}
