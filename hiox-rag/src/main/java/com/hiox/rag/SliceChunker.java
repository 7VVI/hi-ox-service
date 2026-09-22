package com.hiox.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 策略切片器：按 {@link SliceMode} 把整篇解析文本切成块。
 * 统一入口 {@link #slice(String, String, String, SliceMode, Map)}；各模式为纯函数。
 *
 * <p>[page:n] 行分页标记（摄取端预插）在 HEADING_TITLE/BY_PAGE 下用于页码锚点，
 * 其余模式忽略。</p>
 */
public final class SliceChunker {

    /** 自定义切片默认参数。 */
    public static final int DEF_MIN = 1, DEF_MAX = 500, DEF_OVERLAP = 50;
    public static final String DEF_SEPARATOR = "\\n";

    private SliceChunker() {
    }

    /**
     * @param docId      文档 ID
     * @param title      文档标题
     * @param text       解析后的整篇文本
     * @param mode       切片策略（null/blank → AUTO）
     * @param config     策略参数：separator/min/max/overlap（CUSTOM）；target/max/min/overlap 按 token（PARAGRAPH_TOKEN）
     */
    public static List<Chunk> slice(String docId, String title, String text,
                                    SliceMode mode, Map<String, Object> config) {
        SliceMode m = mode == null ? SliceMode.AUTO : mode;
        return switch (m) {
            case QA_PAIR -> byQaPair(docId, title, text);
            case BY_LINE -> byLine(docId, title, text);
            case SINGLE -> single(docId, title, text);
            case BY_PAGE -> byPage(docId, title, text);
            case CUSTOM -> custom(docId, title, text, config);
            case HEADING_TITLE -> byHeading(docId, title, text);
            case PARAGRAPH_TOKEN, AUTO -> byParagraphToken(docId, title, text, config);
        };
    }

    /** 表格类文件是否应走"按行"策略（AUTO 动态解析用）。 */
    public static boolean tabular(String filename) {
        String n = filename == null ? "" : filename.toLowerCase();
        return n.endsWith(".xls") || n.endsWith(".xlsx") || n.endsWith(".csv");
    }

    // ------------------------------------------------------- ⓪ 按 Token+段落切（AUTO 默认）

    /** token 预算默认值：目标 400 / 上限 600 / 下限 60 / 相邻块重叠 80（单位：token 估算值）。 */
    static final int DEF_TARGET_TOKENS = 400;
    static final int DEF_MAX_TOKENS = 600;
    static final int DEF_MIN_TOKENS = 60;
    static final int DEF_OVERLAP_TOKENS = 80;

    /**
     * 按 Token+段落切（参考 WeKnora 自适应分块语义，解决编号行/小节过多导致的碎片化）：
     * <ul>
     *   <li>聚合单元是段落（空行分隔）：小段持续合并直到接近 target；</li>
     *   <li><b>围栏代码块（```/~~~）先抽成原子单元</b>：不按内部空行撕开、不与普通段落
     *       空格拼接；超长代码沿行边界切分（单行超长才按字符硬切），保证每片围栏/代码行完整；</li>
     *   <li>标题段到达且当前块已达 target 的 70% 时优先在标题处收块（不把一节内容跨块撕开）；</li>
     *   <li>超过 max 的普通段按句子边界（。！？；等）切分，片段按原换行拼接；</li>
     *   <li>相邻块携带约 overlap tokens 的尾部重叠（尽量沿行边界取，不拦腰截断代码行）；</li>
     *   <li>结尾不足 min 的小尾巴并入上一块，不产生孤零零的碎块。</li>
     * </ul>
     * config 键：target/max/min/overlap（token 单位，亦可写 targetTokens 等全称）。
     */
    static List<Chunk> byParagraphToken(String docId, String title, String text, Map<String, Object> config) {
        Map<String, Object> cfg = config == null ? Map.of() : config;
        int target = Math.max(50, intVal(cfg.get("targetTokens") != null ? cfg.get("targetTokens") : cfg.get("target"), DEF_TARGET_TOKENS));
        int max = Math.max(target, intVal(cfg.get("maxTokens") != null ? cfg.get("maxTokens") : cfg.get("max"), DEF_MAX_TOKENS));
        int min = Math.max(1, intVal(cfg.get("minTokens") != null ? cfg.get("minTokens") : cfg.get("min"), DEF_MIN_TOKENS));
        int overlap = Math.max(0, Math.min(intVal(cfg.get("overlapTokens") != null ? cfg.get("overlapTokens") : cfg.get("overlap"), DEF_OVERLAP_TOKENS), max / 4));

        // 分页标记独立成段（摄取端插入的 [page:n] 可能在段内行首），便于统一按段处理
        String normalized = text.replaceAll("(?m)^\\s*(\\[page:\\d+\\])\\s*$", "\n\n$1\n\n");
        // 围栏代码块抽成占位段：内部空行不再参与段落分割，围栏与代码保持一体
        // （[ \t\r]*：兼容 Windows 文档 CRLF 行尾——闭合围栏行尾的 \r 不容忽略，否则整段抽取失配）
        List<String> codeBlocks = new ArrayList<>();
        var fenceMatcher = java.util.regex.Pattern
                .compile("(?ms)^[ \\t\\r]*(```|~~~)[^\\n]*\\n.*?\\n[ \\t\\r]*\\1[ \\t\\r]*$")
                .matcher(normalized);
        var normalizedBuf = new StringBuilder();
        while (fenceMatcher.find()) {
            codeBlocks.add(fenceMatcher.group().strip());
            fenceMatcher.appendReplacement(normalizedBuf,
                    java.util.regex.Matcher.quoteReplacement("\n\n\u0001CB" + (codeBlocks.size() - 1) + "\u0001\n\n"));
        }
        fenceMatcher.appendTail(normalizedBuf);
        normalized = normalizedBuf.toString();

        List<String[]> paragraphs = new ArrayList<>(); // [正文, 页码标记 or ""]
        int page = 1;
        for (String rawPara : normalized.split("\\n\\s*\\n")) {
            String para = rawPara.strip();
            if (para.isEmpty()) {
                continue;
            }
            if (isPageMarker(para)) {
                page = parsePage(para);
                continue;
            }
            paragraphs.add(new String[]{para, String.valueOf(page)});
        }

        var out = new ArrayList<Chunk>();
        StringBuilder buf = new StringBuilder();
        int bufTokens = 0;
        int chunkPage = 1;
        boolean chunkStarted = false; // 已装入真实片段（区别于重叠种子）→ 之后不再改写块页码
        String overlapTail = "";

        for (String[] entry : paragraphs) {
            String para = entry[0];
            int pageNow = Integer.parseInt(entry[1]);
            // 结构化段落优先走专用切片（保持结构完整），其余普通段按句子切分：
            // 代码块 > 表格 > 块级公式 > 列表 > 引用块 > HTML 标签块 > 普通段
            String codeIdx = codeIndex(para);
            List<String> pieces;
            if (codeIdx != null) {
                pieces = splitCodeBlock(codeBlocks.get(Integer.parseInt(codeIdx)), max);
            } else if (isTablePara(para)) {
                pieces = splitTableBlock(para, max);
            } else if (isMathBlockPara(para)) {
                pieces = List.of(para); // 块级公式（$$...$$）整体原子
            } else if (isListPara(para)) {
                pieces = splitListBlock(para, max);
            } else if (isQuotePara(para)) {
                pieces = splitQuoteBlock(para, max);
            } else if (isHtmlBlockPara(para)) {
                pieces = splitHtmlBlock(para, max);
            } else {
                pieces = splitBySentence(para, max);
            }
            boolean paraIsHeading = codeIdx == null && !isTablePara(para)
                    && !isMathBlockPara(para) && !isListPara(para)
                    && !isQuotePara(para) && !isHtmlBlockPara(para)
                    && isHeadingPara(para);
            for (int pi = 0; pi < pieces.size(); pi++) {
                String piece = pieces.get(pi);
                int est = estimateTokens(piece);
                // 首片继承段落的标题属性（标题优先断块只在段首判定一次）
                boolean headingStart = paraIsHeading && pi == 0;
                // 预算控制：加入会超 max → 先收块；标题优先断块：已装到 target 七成且新片是标题开头
                boolean overBudget = bufTokens > 0 && bufTokens + est > max;
                boolean preferHeading = headingStart && bufTokens >= target * 7 / 10;
                if (overBudget || preferHeading) {
                    String flushed = flushBuffer(out, docId, title, buf, chunkPage);
                    // 尾部重叠：取上一块末尾约 overlap tokens 作为下一块开头
                    overlapTail = overlap > 0 ? tailByTokens(flushed, overlap) : "";
                    buf.setLength(0);
                    bufTokens = 0;
                    chunkStarted = false;
                    if (!overlapTail.isBlank()) {
                        buf.append(overlapTail).append('\n');
                        bufTokens = estimateTokens(overlapTail);
                    }
                }
                if (!chunkStarted) {
                    chunkPage = pageNow; // 块页码 = 首个真实片段所在页（重叠种子不算）
                    chunkStarted = true;
                }
                if (buf.length() > 0) {
                    buf.append('\n');
                }
                buf.append(piece);
                bufTokens += est;
            }
        }
        if (bufTokens > 0) {
            // 结尾小尾巴并入上一块，避免孤立碎块
            if (bufTokens < min && !out.isEmpty()) {
                Chunk last = out.remove(out.size() - 1);
                out.add(new Chunk(docId, title, last.pageNo(),
                        last.text() + "\n" + buf.toString().strip()));
            } else {
                out.add(new Chunk(docId, title, chunkPage, buf.toString().strip()));
            }
        }
        return out;
    }

    /** 占位段（\u0001CB n\u0001）→ 代码块下标；非占位段返回 null。 */
    private static String codeIndex(String para) {
        var m = java.util.regex.Pattern.compile("\u0001CB(\\d+)\u0001").matcher(para);
        return m.matches() ? m.group(1) : null;
    }

    /**
     * 段落是否是 Markdown 管道表格：≥2 个非空行且全部以 | 开头（允许行内空白）。
     * 表格行整体是结构化数据，绝不能按句子切分或空格拼接。
     */
    static boolean isTablePara(String para) {
        if (para == null || para.length() < 4) {
            return false;
        }
        int rows = 0;
        for (String line : para.split("\n")) {
            String l = line.strip();
            if (l.isEmpty()) {
                continue;
            }
            if (!l.startsWith("|")) {
                return false;
            }
            rows++;
        }
        return rows >= 2;
    }

    /**
     * 表格切片：预算内整表单块；超预算沿行边界切，且<b>每一片都复制表头行</b>
     * （表头 + |---| 分隔行）——任何一片被独立检索命中时都能知道列含义，
     * 行数据永不拦腰截断。表头按前两行识别（首行 + 分隔行；无分隔行时只复制首行）。
     */
    static List<String> splitTableBlock(String table, int maxTokens) {
        var lines = new ArrayList<String>();
        for (String l : table.split("\n")) {
            if (!l.strip().isEmpty()) {
                lines.add(l.strip());
            }
        }
        if (lines.size() < 2) {
            return List.of(table);
        }
        // 表头：首行 + 可能的分隔行（|---|---| 形态）
        int headerEnd = 1;
        if (lines.size() > 1 && lines.get(1).matches("\\|?[\\s:|-]+\\|?.*")) {
            String second = lines.get(1).replaceAll("[^|]", "");
            if (second.length() >= 2) { // 至少 |--| 形态
                headerEnd = 2;
            }
        }
        List<String> header = lines.subList(0, headerEnd);
        int headerTokens = estimateTokens(String.join("\n", header));

        if (estimateTokens(table) <= maxTokens) {
            return List.of(String.join("\n", lines));
        }
        var pieces = new ArrayList<String>();
        var cur = new StringBuilder(String.join("\n", header));
        int curTokens = headerTokens;
        for (int i = headerEnd; i < lines.size(); i++) {
            int lt = estimateTokens(lines.get(i));
            // 单行超预算（罕见）：原样成片兜底
            if (curTokens + lt > maxTokens && curTokens > headerTokens) {
                pieces.add(cur.toString());
                cur.setLength(0);
                cur.append(String.join("\n", header));
                curTokens = headerTokens;
            }
            cur.append('\n').append(lines.get(i));
            curTokens += lt;
        }
        if (curTokens > headerTokens || pieces.isEmpty()) {
            pieces.add(cur.toString());
        }
        return pieces;
    }

    // ------------------------------------------------------- 公式 / 列表 / 引用 / HTML 块保护

    /** 段落是否是块级 LaTeX 公式（$$ ... $$ 独占段落）：首行以 $$ 开头且末行以 $$ 结尾。 */
    static boolean isMathBlockPara(String para) {
        String[] lines = para.split("\n");
        String first = lines[0].strip();
        String last = lines[lines.length - 1].strip();
        if (first.startsWith("$$") && last.endsWith("$$") && (lines.length >= 2 || first.length() > 4)) {
            return lines.length == 1 || !last.equals(first) || first.length() > 4;
        }
        return false;
    }

    /** 列表项行前缀：- / * / + / 数字. / 数字) / 中文序号、。 */
    private static final java.util.regex.Pattern LIST_ITEM_PREFIX =
            java.util.regex.Pattern.compile("\\s*(?:[-*+]|\\d+[.)]|[一二三四五六七八九十]+[、.])\\s+.*");

    /** 行首缩进宽度（制表符按 4 计）。 */
    private static int indentOf(String line) {
        int n = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == ' ') n++;
            else if (c == '\t') n += 4;
            else break;
        }
        return n;
    }

    /** 段落是否是列表块：≥2 行，且多数非空行是列表项或列表项的缩进延续行。 */
    static boolean isListPara(String para) {
        String[] lines = para.split("\n");
        int items = 0;
        int nonEmpty = 0;
        int baseIndent = -1;
        for (String l : lines) {
            if (l.strip().isEmpty()) {
                continue;
            }
            nonEmpty++;
            if (LIST_ITEM_PREFIX.matcher(l).matches()) {
                if (baseIndent < 0) {
                    baseIndent = indentOf(l);
                }
                if (indentOf(l) <= baseIndent + 1) {
                    items++;
                }
            }
        }
        return nonEmpty >= 2 && items >= 2 && items * 2 >= nonEmpty;
    }

    /**
     * 列表切片：预算内整块原子；超预算按列表项聚合（一个 item 及其缩进延续行为最小单元，
     * item 本身绝不拆开——半截列表项的语义与半句无异）。
     */
    static List<String> splitListBlock(String para, int maxTokens) {
        if (estimateTokens(para) <= maxTokens) {
            return List.of(para);
        }
        // 按 item 分组：item 首行 + 后续更深缩进/非 item 行
        var items = new ArrayList<String>();
        var cur = new StringBuilder();
        int baseIndent = -1;
        for (String line : para.split("\n")) {
            boolean isItem = LIST_ITEM_PREFIX.matcher(line).matches();
            if (isItem && (baseIndent < 0 || indentOf(line) <= baseIndent + 1)) {
                if (baseIndent < 0) {
                    baseIndent = indentOf(line);
                }
                if (cur.length() > 0) {
                    items.add(cur.toString().strip());
                    cur.setLength(0);
                }
            }
            if (cur.length() > 0) {
                cur.append('\n');
            }
            cur.append(line);
        }
        if (cur.length() > 0) {
            items.add(cur.toString().strip());
        }
        if (items.size() <= 1) {
            return List.of(para); // 无 item 边界可切，整体兜底
        }
        var pieces = new ArrayList<String>();
        var buf = new StringBuilder();
        int bufTokens = 0;
        for (String item : items) {
            int it = estimateTokens(item);
            if (bufTokens > 0 && bufTokens + it > maxTokens) {
                pieces.add(buf.toString());
                buf.setLength(0);
                bufTokens = 0;
            }
            if (buf.length() > 0) {
                buf.append('\n');
            }
            buf.append(item);
            bufTokens += it;
        }
        if (bufTokens > 0) {
            pieces.add(buf.toString());
        }
        return pieces;
    }

    /** 段落是否是引用块：≥2 行且全部以 > 开头。 */
    static boolean isQuotePara(String para) {
        int rows = 0;
        for (String l : para.split("\n")) {
            if (l.strip().isEmpty()) {
                continue;
            }
            if (!l.strip().startsWith(">")) {
                return false;
            }
            rows++;
        }
        return rows >= 2;
    }

    /** 引用块切片：预算内整块；超预算沿行边界切（每行自带 > 前缀，引用语义随行保留）。 */
    static List<String> splitQuoteBlock(String para, int maxTokens) {
        return splitByLines(para, maxTokens);
    }

    /** 段落是否是 HTML/XML 标签块：≥2 行且多数以 < 开头（标签行或标签内文本行）。 */
    static boolean isHtmlBlockPara(String para) {
        String[] lines = para.split("\n");
        int tagStart = 0;
        int nonEmpty = 0;
        for (String l : lines) {
            String s = l.strip();
            if (s.isEmpty()) {
                continue;
            }
            nonEmpty++;
            if (s.startsWith("<")) {
                tagStart++;
            }
        }
        // 首行必须是标签行，且过半行以 < 开头（标签对块特征）
        return nonEmpty >= 2 && tagStart * 2 > nonEmpty && lines[0].strip().startsWith("<");
    }

    /** HTML/XML 标签块切片：沿行边界切（标签行完整；跨行标签对的内部文本行也不截断）。 */
    static List<String> splitHtmlBlock(String para, int maxTokens) {
        return splitByLines(para, maxTokens);
    }

    /** 通用行边界切分：行完整聚合到预算（引用/HTML 等行自含结构的块共用）。 */
    private static List<String> splitByLines(String para, int maxTokens) {
        if (estimateTokens(para) <= maxTokens) {
            return List.of(para);
        }
        var pieces = new ArrayList<String>();
        var cur = new StringBuilder();
        int curTokens = 0;
        for (String line : para.split("\n", -1)) {
            int lt = estimateTokens(line);
            if (lt > maxTokens && cur.length() == 0) {
                pieces.add(line); // 单行超长兜底
                continue;
            }
            if (curTokens > 0 && curTokens + lt > maxTokens) {
                pieces.add(cur.toString());
                cur.setLength(0);
                curTokens = 0;
            }
            if (cur.length() > 0) {
                cur.append('\n');
            }
            cur.append(line);
            curTokens += lt;
        }
        if (curTokens > 0) {
            pieces.add(cur.toString());
        }
        return pieces;
    }

    // ------------------------------------------------------- 行内元素保护（硬切安全点）

    /** 行内不可截断区间：行内代码（含双反引号）、链接/图片 [text](url)、行内公式 $...$。 */
    private static final java.util.regex.Pattern INLINE_ATOMIC = java.util.regex.Pattern.compile(
            "(`+[^`\\n]+`+|!?\\[[^\\]\\n]*\\]\\([^)\\n]*\\)|\\$[^$\\n]+\\$)");

    /**
     * 计算单句硬切的字符数时避开行内原子区间：把落点移到区间结束后。
     *
     * @return 安全的 end 偏移（不超过 len）
     */
    static int safeHardCut(String s, int from, int cutChars) {
        int end = Math.min(s.length(), from + cutChars);
        if (end >= s.length()) {
            return end;
        }
        var m = INLINE_ATOMIC.matcher(s);
        while (m.find()) {
            if (m.start() < end && m.end() > end) {
                end = Math.min(s.length(), m.end()); // 落在区间内 → 移到区间后
                if (end >= s.length()) {
                    return end;
                }
            }
        }
        return end;
    }

    /**
     * 超长代码块切分：沿行边界聚合到 ≤maxTokens 的片（保持代码行完整）；
     * 单行仍超 max 才按字符硬切（最后手段）。围栏行始终贴在所属片内。
     */
    static List<String> splitCodeBlock(String code, int maxTokens) {
        if (estimateTokens(code) <= maxTokens) {
            return List.of(code);
        }
        var pieces = new ArrayList<String>();
        var cur = new StringBuilder();
        int curTokens = 0;
        for (String line : code.split("\n", -1)) {
            int lt = estimateTokens(line);
            if (lt > maxTokens) {
                // 单行超长（如 minified 代码/长 URL）：先收当前片，再按 token 比例硬切该行
                //（代码行内的行内代码/链接标记同样避开）
                if (curTokens > 0) {
                    pieces.add(cur.toString());
                    cur.setLength(0);
                    curTokens = 0;
                }
                int cutChars = Math.max(50, line.length() * maxTokens / lt);
                for (int i = 0; i < line.length(); ) {
                    int end = safeHardCut(line, i, cutChars);
                    pieces.add(line.substring(i, end));
                    i = end;
                }
                continue;
            }
            if (curTokens > 0 && curTokens + lt > maxTokens) {
                pieces.add(cur.toString());
                cur.setLength(0);
                curTokens = 0;
            }
            if (cur.length() > 0) {
                cur.append('\n');
            }
            cur.append(line);
            curTokens += lt;
        }
        if (curTokens > 0) {
            pieces.add(cur.toString());
        }
        // 收尾围栏（```）必须贴着最后一片代码，不允许孤立成片
        for (int i = 0; i < pieces.size(); i++) {
            String p = pieces.get(i).strip();
            if (p.startsWith("```") || p.startsWith("~~~")) {
                String fence = p.substring(0, 3);
                boolean onlyFence = p.lines().allMatch(l -> l.strip().startsWith(fence));
                if (onlyFence && i > 0) {
                    pieces.set(i - 1, pieces.get(i - 1) + "\n" + p);
                    pieces.remove(i);
                }
            }
        }
        return pieces;
    }

    /** 段落是否是标题段（Markdown 标题 / 中文章节 / 编号行）。 */
    static boolean isHeadingPara(String para) {
        String firstLine = para.lines().findFirst().orElse("");
        return isHeading(firstLine);
    }

    /**
     * token 估算：CJK 及全角字符约 1 字 1 token，其余（拉丁字母数字）约 4 字符 1 token。
     * 与主流分词器的量级一致即可，无需精确对齐某个 tokenizer。
     */
    static int estimateTokens(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x2E80 && !Character.isWhitespace(c)) {
                cjk++;
            } else if (!Character.isWhitespace(c)) {
                other++;
            }
        }
        return cjk + (other + 3) / 4;
    }

    /** 超长段落按句子边界（。！？!?；; 与换行）切成 ≤maxTokens 的片；单句超长按 token 比例硬切。 */
    static List<String> splitBySentence(String para, int maxTokens) {
        if (estimateTokens(para) <= maxTokens) {
            return List.of(para);
        }
        var pieces = new ArrayList<String>();
        var cur = new StringBuilder();
        int curTokens = 0;
        for (String sent : para.split("(?<=[。！？!?；;\\n])")) {
            String s = sent.strip();
            if (s.isEmpty()) {
                continue;
            }
            int st = estimateTokens(s);
            if (st > maxTokens) {
                // 单句超长：按 token 比例近似换算字符数硬切（避开行内代码/链接/公式区间）
                if (curTokens > 0) {
                    pieces.add(cur.toString());
                    cur.setLength(0);
                    curTokens = 0;
                }
                int cutChars = Math.max(50, s.length() * maxTokens / st);
                for (int i = 0; i < s.length(); ) {
                    int end = safeHardCut(s, i, cutChars);
                    String hard = s.substring(i, end);
                    pieces.add(hard);
                    i = end;
                }
                continue;
            }
            if (curTokens > 0 && curTokens + st > maxTokens) {
                pieces.add(cur.toString());
                cur.setLength(0);
                curTokens = 0;
            }
            if (cur.length() > 0) {
                cur.append('\n'); // 按换行拼接，保留原文多行结构（列表/短代码行不被空格改写）
            }
            cur.append(s);
            curTokens += st;
        }
        if (curTokens > 0) {
            pieces.add(cur.toString());
        }
        return pieces;
    }

    /** 收块并返回块文本（供重叠尾部计算）。 */
    private static String flushBuffer(List<Chunk> out, String docId, String title,
                                      StringBuilder buf, int page) {
        String s = buf.toString().strip();
        buf.setLength(0);
        if (!s.isEmpty()) {
            out.add(new Chunk(docId, title, page, s));
        }
        return s;
    }

    /**
     * 取文本末尾约 maxTokens 的内容（token→字符按该文本自身的密度换算）。
     * 截断点推进到行首（不从行中间开始）；尾部候选区间内存在围栏行（```/~~~）
     * 或表格行（连续 ≥2 行以 | 开头）时，种子一律退到该结构末尾之后——
     * 种子绝不含围栏/表格、也绝不起始于代码块或表格内部（把半截代码/半张表
     * 复制成下一块开头，读者视角即"内容凭空断在半截"）。退完过短则放弃重叠。
     */
    static String tailByTokens(String s, int maxTokens) {
        if (s == null || s.isEmpty() || estimateTokens(s) <= maxTokens) {
            return s == null ? "" : s;
        }
        int total = estimateTokens(s);
        int cutChars = s.length() * maxTokens / total;
        int from = s.length() - cutChars;
        // 推进到行边界（200 字内找不到换行则放弃，按原样截断）
        int nl = s.indexOf('\n', from);
        if (nl >= 0 && nl - from <= 200) {
            from = nl + 1;
        }
        // 尾部候选区间（from..末尾）内出现结构行（围栏/表格/列表项/公式/HTML 标签）
        // → 种子退到该结构末尾之后
        int retreatTo = -1;
        int probe = from;
        int consecutiveTable = 0;
        int consecutiveStructure = 0; // 表格/列表/公式/HTML 连续结构行
        while (probe < s.length()) {
            int lineEnd = s.indexOf('\n', probe);
            if (lineEnd < 0) {
                lineEnd = s.length();
            }
            String line = s.substring(probe, lineEnd).trim();
            if (line.startsWith("```") || line.startsWith("~~~")) {
                retreatTo = lineEnd;
                consecutiveTable = 0;
                consecutiveStructure = 0;
            } else {
                boolean structural = line.startsWith("|") || line.startsWith("$$")
                        || line.startsWith("<") || LIST_ITEM_PREFIX.matcher(line).matches();
                if (structural) {
                    consecutiveStructure++;
                    if (consecutiveStructure >= 2) {
                        retreatTo = lineEnd; // 结构行延续中，持续后移
                    }
                } else {
                    consecutiveStructure = 0;
                }
                consecutiveTable = 0; // 兼容旧计数（并入 structural）
            }
            if (lineEnd >= s.length()) {
                break;
            }
            probe = lineEnd + 1;
        }
        if (retreatTo >= 0) {
            from = retreatTo + 1;
        }
        if (from >= s.length()) {
            return "";
        }
        String tail = s.substring(from).strip();
        // 结构全跳完后种子所剩无几 → 放弃重叠
        return estimateTokens(tail) < maxTokens / 4 ? "" : tail;
    }

    // ------------------------------------------------------- ① 标题段落切

    /**
     * Markdown 标题/中文序号/编号行视为标题锚点，标题与其下正文聚为一块；
     * 无标题结构时退化为段落聚合（复用 {@link Chunker}）。
     */
    static List<Chunk> byHeading(String docId, String title, String text) {
        if (!hasHeadingStructure(text)) {
            return new Chunker(600, 900).split(docId, title, text);
        }
        var out = new ArrayList<Chunk>();
        int page = 1;
        var cur = new StringBuilder();
        for (String raw : text.split("\n")) {
            String line = raw.strip();
            if (isPageMarker(line)) {
                page = parsePage(line);
                continue;
            }
            if (line.isEmpty()) {
                continue;
            }
            if (isHeading(line) && cur.length() > 0) {
                out.add(new Chunk(docId, title, page, cur.toString().strip()));
                cur.setLength(0);
            }
            if (cur.length() > 0) {
                cur.append('\n');
            }
            cur.append(line);
            // 单块超过 900 字硬切，防止单标题下正文过长
            while (cur.length() > 900) {
                out.add(new Chunk(docId, title, page, cur.substring(0, 900)));
                cur.delete(0, 900);
            }
        }
        if (cur.length() > 0) {
            out.add(new Chunk(docId, title, page, cur.toString().strip()));
        }
        return out;
    }

    private static boolean hasHeadingStructure(String text) {
        return text.lines().anyMatch(SliceChunker::isHeading);
    }

    static boolean isHeading(String line) {
        if (line.startsWith("#")) {
            return true; // Markdown 标题
        }
        if (line.length() <= 60 && (line.startsWith("第") && line.contains("章")
                || line.startsWith("第") && line.contains("节"))) {
            return true; // 中文章节
        }
        return line.length() <= 60
                && (line.matches("\\d+(\\.\\d+)*[\\.、）)]?\\s*\\S.*")
                    || line.matches("[一二三四五六七八九十]+[、\\.].*"));
    }

    // ------------------------------------------------------- ② 问答对切

    /**
     * "问：…\n答：…" / "Q:…\nA:…" / "问题：…\n答案：…" 为一对；
     * 无配对标记时按"一行为问、下一非空行为答"的降级启发式不启用——
     * 直接整段返回单块（交由上层 FAQ 抽取器处理更可靠），此处只处理显式配对。
     */
    static List<Chunk> byQaPair(String docId, String title, String text) {
        var out = new ArrayList<Chunk>();
        var cur = new StringBuilder();
        boolean inAnswer = false;
        for (String raw : text.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (isPageMarker(line)) {
                continue;
            }
            boolean isQ = isQaQuestion(line);
            if (isQ && cur.length() > 0) {
                out.add(new Chunk(docId, title, 1, cur.toString().strip()));
                cur.setLength(0);
                inAnswer = false;
            }
            if (cur.length() > 0) {
                cur.append('\n');
            }
            cur.append(line);
            if (isA(line)) {
                inAnswer = true;
            }
        }
        if (cur.length() > 0) {
            out.add(new Chunk(docId, title, 1, cur.toString().strip()));
        }
        return out;
    }

    private static boolean isQaQuestion(String line) {
        for (String p : new String[]{"问：", "问:", "Q：", "Q:", "问题：", "问题:"}) {
            if (line.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isA(String line) {
        for (String p : new String[]{"答：", "答:", "A：", "A:", "答案：", "答案:"}) {
            if (line.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------- ③ 按行切（表格）

    /** 每非空行一块（表格行自带完整语义）；[page:] 标记跳过。 */
    static List<Chunk> byLine(String docId, String title, String text) {
        var out = new ArrayList<Chunk>();
        int page = 1;
        for (String raw : text.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty() || isPageMarker(line)) {
                if (isPageMarker(line)) {
                    page = parsePage(line);
                }
                continue;
            }
            out.add(new Chunk(docId, title, page, line));
        }
        return out;
    }

    // ------------------------------------------------------- ⑤ 自定义切

    @SuppressWarnings("unchecked")
    static List<Chunk> custom(String docId, String title, String text, Map<String, Object> config) {
        Map<String, Object> cfg = config == null ? Map.of() : config;
        String sep = str(cfg.get("separator"), DEF_SEPARATOR);
        int min = intVal(cfg.get("min"), DEF_MIN);
        int max = intVal(cfg.get("max"), DEF_MAX);
        int overlap = intVal(cfg.get("overlap"), DEF_OVERLAP);
        max = Math.max(min, max);
        overlap = Math.max(0, Math.min(overlap, max / 2));

        // 分隔符支持转义写法（\n \t | 等），按字面分割
        String realSep = sep.replace("\\n", "\n").replace("\\t", "\t").replace("\\r", "");
        String[] parts = text.split(java.util.regex.Pattern.quote(realSep));

        var out = new ArrayList<Chunk>();
        int page = 1;
        var cur = new StringBuilder();
        for (String part : parts) {
            String p = part.strip();
            if (p.isEmpty()) {
                continue;
            }
            if (isPageMarker(p)) {
                page = parsePage(p);
                continue;
            }
            if (cur.length() > 0) {
                cur.append('\n');
            }
            cur.append(p);
            while (cur.length() >= max) {
                out.add(new Chunk(docId, title, page, cur.substring(0, max)));
                String rest = cur.substring(Math.max(0, max - overlap));
                cur.setLength(0);
                cur.append(rest);
            }
        }
        if (cur.length() >= min) {
            out.add(new Chunk(docId, title, page, cur.toString().strip()));
        }
        return out;
    }

    // ------------------------------------------------------- ⑥ 按页切

    /** [page:n] 标记为页界；无标记时整篇一块。pdf/ppt 的 Tika 文本带分页符 \f 时同样切开。 */
    static List<Chunk> byPage(String docId, String title, String text) {
        var out = new ArrayList<Chunk>();
        var cur = new StringBuilder();
        int page = 1;
        for (String raw : text.split("\n", -1)) {
            String line = raw.strip();
            if (isPageMarker(line)) {
                flushPage(out, docId, title, cur, page);
                page = parsePage(line);
                continue;
            }
            if (line.equals("\f")) {
                flushPage(out, docId, title, cur, page++);
                continue;
            }
            if (cur.length() > 0) {
                cur.append('\n');
            }
            cur.append(raw);
        }
        flushPage(out, docId, title, cur, page);
        return out;
    }

    private static void flushPage(List<Chunk> out, String docId, String title,
                                  StringBuilder cur, int page) {
        String s = cur.toString().strip();
        cur.setLength(0);
        if (!s.isEmpty()) {
            out.add(new Chunk(docId, title, page, s));
        }
    }

    // ------------------------------------------------------- ⑦ 单切片

    static List<Chunk> single(String docId, String title, String text) {
        String s = text.strip();
        return s.isEmpty() ? List.of() : List.of(new Chunk(docId, title, 1, s));
    }

    // ------------------------------------------------------- utils

    private static boolean isPageMarker(String line) {
        return line.startsWith("[page:") && line.endsWith("]");
    }

    private static int parsePage(String line) {
        try {
            return Integer.parseInt(line.replace("[page:", "").replace("]", "").trim());
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private static String str(Object v, String def) {
        return v == null || String.valueOf(v).isBlank() ? def : String.valueOf(v);
    }

    private static int intVal(Object v, int def) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (Exception e) {
            return def;
        }
    }
}
