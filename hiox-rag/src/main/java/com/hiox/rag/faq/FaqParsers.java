package com.hiox.rag.faq;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FAQ 问答对解析器（策略分发，覆盖 docs/faq 四份文档的格式差异）：
 * <ul>
 *   <li>RTK：{@code 问题描述：解决方案}（冒号分隔，同行）</li>
 *   <li>海洋：{@code 问题？ 答：解决方案}</li>
 *   <li>三维：{@code 问题：} 换行后跟解决方案（跨段落，状态机累积）</li>
 *   <li>全站仪：分类标题 + {@code 问题表现：… 解决方案：…} 双标记切块</li>
 * </ul>
 * 公共约定：{@code 一、 / 1. } 开头的行为分类标题；空行跳过。
 */
public final class FaqParsers {

    private static final Logger log = LoggerFactory.getLogger(FaqParsers.class);

    /** 匹配 "一、 账号、授权与网络问题 (1-45)" / "1. 注册码与授权问题" */
    private static final Pattern CATEGORY =
            Pattern.compile("^(?:[一二三四五六七八九十]+、|\\d+\\.\\s*)(.+)");

    public static final String RTK = "RTK";
    public static final String MARINE = "MARINE";
    public static final String THREE_D = "THREE_D";
    public static final String TOTAL_STATION = "TOTAL_STATION";

    private FaqParsers() {
    }

    /** 按文件名关键词分发到对应格式解析器。 */
    public static List<FaqEntry> parse(String filename, String text) {
        if (filename.contains("海洋")) {
            return parseMarine(text);
        }
        if (filename.contains("三维")) {
            return parseThreeD(text);
        }
        if (filename.contains("全站仪")) {
            return parseTotalStation(text);
        }
        return parseRtk(text);
    }

    /** RTK 格式：冒号分隔，同行。 */
    public static List<FaqEntry> parseRtk(String text) {
        List<FaqEntry> result = new ArrayList<>();
        String category = "";
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher m = CATEGORY.matcher(line);
            if (m.matches()) {
                category = m.group(1).strip();
                continue;
            }
            int idx = line.indexOf('：');
            if (idx > 5 && idx < line.length() - 1) {   // 冒号前有足够文字才算问题
                result.add(new FaqEntry(
                        line.substring(0, idx).trim(),
                        line.substring(idx + 1).trim(),
                        RTK, category));
            }
        }
        return result;
    }

    /** 海洋格式：问题？ 答：解决方案（同行）。 */
    public static List<FaqEntry> parseMarine(String text) {
        List<FaqEntry> result = new ArrayList<>();
        String category = "";
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher m = CATEGORY.matcher(line);
            if (m.matches()) {
                category = m.group(1).strip();
                continue;
            }
            int qi = line.indexOf('？');
            int ai = line.indexOf("答：");
            if (qi > 0 && ai > qi) {
                result.add(new FaqEntry(
                        line.substring(0, qi + 1).trim(),
                        line.substring(ai + 2).trim(),
                        MARINE, category));
            }
        }
        return result;
    }

    /** 三维格式：问题以冒号结尾，解决方案跨行累积（状态机）。 */
    public static List<FaqEntry> parseThreeD(String text) {
        List<FaqEntry> result = new ArrayList<>();
        String category = "";
        String pendingQuestion = null;
        StringBuilder answerBuf = new StringBuilder();

        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher m = CATEGORY.matcher(line);
            if (m.matches()) {
                flush(pendingQuestion, answerBuf, THREE_D, category, result);
                pendingQuestion = null;
                answerBuf.setLength(0);
                category = m.group(1).strip();
                continue;
            }
            if (line.endsWith("：")) {                    // 以冒号结尾 → 新问题
                flush(pendingQuestion, answerBuf, THREE_D, category, result);
                pendingQuestion = line;
                answerBuf.setLength(0);
            } else if (pendingQuestion != null) {          // 否则归入当前答案
                answerBuf.append(line).append(" ");
            }
        }
        flush(pendingQuestion, answerBuf, THREE_D, category, result);
        return result;
    }

    /** 全站仪格式：问题表现：/解决方案：双标记切块。 */
    public static List<FaqEntry> parseTotalStation(String text) {
        List<FaqEntry> result = new ArrayList<>();
        String category = "";
        String question = null;
        StringBuilder answerBuf = new StringBuilder();

        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher m = CATEGORY.matcher(line);
            if (m.matches() && !line.startsWith("问题")) {
                if (question != null) {
                    result.add(new FaqEntry(question, answerBuf.toString().trim(),
                            TOTAL_STATION, category));
                    question = null;
                    answerBuf.setLength(0);
                }
                category = m.group(1).strip();
                continue;
            }
            if (line.startsWith("问题表现：")) {
                if (question != null) {
                    result.add(new FaqEntry(question, answerBuf.toString().trim(),
                            TOTAL_STATION, category));
                    answerBuf.setLength(0);
                }
                question = line.substring(5).trim();
            } else if (line.startsWith("解决方案：")) {
                String rest = line.substring(5).trim();
                if (!rest.isEmpty()) {
                    answerBuf.append(rest).append(" ");
                }
            } else if (question != null) {
                answerBuf.append(line).append(" ");
            }
        }
        if (question != null) {
            result.add(new FaqEntry(question, answerBuf.toString().trim(),
                    TOTAL_STATION, category));
        }
        return result;
    }

    /** 三维解析器的收尾：有挂起问题且答案非空才落条目。 */
    private static void flush(String q, StringBuilder ans, String line,
                              String category, List<FaqEntry> out) {
        if (q != null && ans.length() > 0) {
            out.add(new FaqEntry(q, ans.toString().trim(), line, category));
        }
    }

    /** 去重：问题文本归一化（去空白）后全局唯一。 */
    public static void dedup(List<FaqEntry> entries) {
        Set<String> seen = new HashSet<>();
        entries.removeIf(e -> !seen.add(e.getQuestion().replaceAll("\\s+", "")));
    }

    /** 质量检查：输出每个来源的切分条数（首跑人工核对用）。 */
    public static void logCounts(String source, int count) {
        log.info("[faq] {} 切分条数：{}", source, count);
    }
}