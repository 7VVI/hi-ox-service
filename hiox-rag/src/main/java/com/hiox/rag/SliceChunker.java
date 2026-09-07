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
     * @param config     策略参数：separator/min/max/overlap（仅 CUSTOM 消费）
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
            case HEADING_TITLE, AUTO -> byHeading(docId, title, text);
        };
    }

    /** 表格类文件是否应走"按行"策略（AUTO 动态解析用）。 */
    public static boolean tabular(String filename) {
        String n = filename == null ? "" : filename.toLowerCase();
        return n.endsWith(".xls") || n.endsWith(".xlsx") || n.endsWith(".csv");
    }

    // ------------------------------------------------------- ① 标题段落切（默认）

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
