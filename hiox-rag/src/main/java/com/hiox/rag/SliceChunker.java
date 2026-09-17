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
     *   <li>标题段到达且当前块已达 target 的 70% 时优先在标题处收块（不把一节内容跨块撕开）；</li>
     *   <li>超过 max 的单段按句子边界（。！？；等）切分，单句超长再按 token 比例硬切；</li>
     *   <li>相邻块携带约 overlap tokens 的尾部重叠，块间语义不断裂；</li>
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
            boolean paraIsHeading = isHeadingPara(para);
            // 超长段落先按句子切成预算内的小片，再逐片进聚合（单句超长按比例硬切）
            List<String> pieces = splitBySentence(para, max);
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
                // 单句超长：按 token 比例近似换算字符数硬切
                if (curTokens > 0) {
                    pieces.add(cur.toString());
                    cur.setLength(0);
                    curTokens = 0;
                }
                int cutChars = Math.max(50, s.length() * maxTokens / st);
                for (int i = 0; i < s.length(); ) {
                    int end = Math.min(s.length(), i + cutChars);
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
                cur.append(' ');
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

    /** 取文本末尾约 maxTokens 的内容（token→字符按该文本自身的密度换算）。 */
    static String tailByTokens(String s, int maxTokens) {
        if (s == null || s.isEmpty() || estimateTokens(s) <= maxTokens) {
            return s == null ? "" : s;
        }
        int total = estimateTokens(s);
        int cutChars = s.length() * maxTokens / total;
        return s.substring(s.length() - cutChars).strip();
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
