package com.hiox.server.service.wiki;

import com.hiox.common.Json;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wiki 互链工具（参考 WeKnora wiki_linkify）：把正文里出现的其他页面标题/别名
 * 自动替换为 {@code [[slug]]} 互链语法，并提取已有出链。
 *
 * <p>规则：每个引用条目（标题或别名）只在全文首次出现处链接一次；
 * 已处于 {@code [[...]]} 内的文本不再二次链接；按名称长度降序匹配（长词优先，
 * 避免「RTK 接收机」被「RTK」抢先截断）；别名忽略大小写（拉丁字母）。</p>
 */
public final class WikiLinkify {

    /** [[slug]] 互链语法。 */
    private static final Pattern WIKI_LINK = Pattern.compile("\\[\\[([^\\]]+)\\]\\]");

    private WikiLinkify() {
    }

    /** 可被链接的页面引用（排除自身）。 */
    public record PageRef(long pageId, String slug, String title, List<String> aliases) {
    }

    /**
     * 互链保护段：围栏代码块 / 行内代码 / 已有 [[...]] 链接内的文本一律不改写——
     * 否则 SQL 示例中的实体名会被替换成互链标记，直接破坏代码示例（对齐 WeKnora wiki_linkify 语义）。
     */
    private static final Pattern PROTECTED = Pattern.compile("```[\\s\\S]*?```|`[^`\\n]*`|\\[\\[[^\\]]+\\]\\]");

    /** 互链候选词条：页面标题或别名 + 目标 slug。 */
    private record Term(String text, String slug) {
    }

    /**
     * 对一篇正文执行互链：返回追加 {@code [[slug]]} 后的内容。
     *
     * @param content 原始 Markdown 正文
     * @param others  其他页面的引用（不含当前页）
     */
    public static String link(String content, List<PageRef> others) {
        if (content == null || content.isBlank() || others == null || others.isEmpty()) {
            return content == null ? "" : content;
        }
        // 候选词条：标题 + 别名，长词优先
        List<Term> terms = new ArrayList<>();
        for (PageRef ref : others) {
            LinkedHashSet<String> names = new LinkedHashSet<>();
            if (ref.title() != null && ref.title().strip().length() >= 2) {
                names.add(ref.title().strip());
            }
            for (String a : ref.aliases() == null ? List.<String>of() : ref.aliases()) {
                if (a != null && a.strip().length() >= 2) {
                    names.add(a.strip());
                }
            }
            for (String n : names) {
                terms.add(new Term(n, ref.slug()));
            }
        }
        terms.sort(Comparator.comparingInt((Term t) -> t.text().length()).reversed());
        if (terms.isEmpty()) {
            return content;
        }
        // 按保护段切分：围栏/行内代码/已有链接原样保留，仅对 unprotected 文本做替换
        StringBuilder sb = new StringBuilder(content.length() + 64);
        Matcher protectedMatcher = PROTECTED.matcher(content);
        int last = 0;
        while (protectedMatcher.find()) {
            sb.append(applyTerms(content.substring(last, protectedMatcher.start()), terms));
            sb.append(content, protectedMatcher.start(), protectedMatcher.end());
            last = protectedMatcher.end();
        }
        sb.append(applyTerms(content.substring(last), terms));
        return sb.toString();
    }

    /** 对一段 unprotected 文本依次应用全部词条（每词条仅首次出现替换）。 */
    private static String applyTerms(String segment, List<Term> terms) {
        for (Term term : terms) {
            segment = linkFirstOccurrence(segment, term.text(), term.slug());
        }
        return segment;
    }

    /** 单词条首次出现替换（拉丁字母忽略大小写）；跳过已有 [[...]] 区间内的命中（含先前插入的链接）。 */
    private static String linkFirstOccurrence(String segment, String term, String slug) {
        boolean ascii = term.chars().allMatch(c -> c < 0x80);
        int[][] spans = linkSpans(segment);
        for (int i = 0; i <= segment.length() - term.length(); i++) {
            if (insideSpans(spans, i) || insideSpans(spans, i + term.length() - 1)) {
                continue;
            }
            if (regionMatches(segment, i, term, ascii)) {
                return segment.substring(0, i) + "[[" + slug + "]]"
                        + segment.substring(i + term.length());
            }
        }
        return segment;
    }

    /** 当前文本中全部 [[...]] 区间 [start, end)。 */
    private static int[][] linkSpans(String text) {
        Matcher m = WIKI_LINK.matcher(text);
        List<int[]> spans = new ArrayList<>();
        while (m.find()) {
            spans.add(new int[]{m.start(), m.end()});
        }
        return spans.toArray(new int[0][]);
    }

    private static boolean insideSpans(int[][] spans, int pos) {
        for (int[] s : spans) {
            if (pos >= s[0] && pos < s[1]) {
                return true;
            }
        }
        return false;
    }

    private static boolean regionMatches(String segment, int start, String term, boolean ignoreCaseAscii) {
        if (ignoreCaseAscii) {
            return segment.regionMatches(true, start, term, 0, term.length());
        }
        return segment.startsWith(term, start);
    }

    /** 提取正文中的全部出链 slug（去重、按出现顺序）。 */
    public static List<String> extractLinks(String content) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (content == null) {
            return List.of();
        }
        Matcher m = WIKI_LINK.matcher(content);
        while (m.find()) {
            String slug = m.group(1).strip();
            if (!slug.isEmpty()) {
                out.add(slug);
            }
        }
        return new ArrayList<>(out);
    }

    /** JSON 数组串 → List<String>（别名/出链通用解析；损坏输入返回空列表）。 */
    public static List<String> parseAliases(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> out = new ArrayList<>();
            Json.MAPPER.readTree(json).forEach(n -> out.add(n.asText("")));
            return out;
        } catch (Exception broken) {
            return List.of();
        }
    }
}
