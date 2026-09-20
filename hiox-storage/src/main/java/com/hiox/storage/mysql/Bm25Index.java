package com.hiox.storage.mysql;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 内存 BM25 倒排索引（零依赖，纯 Java）：KB 分块词法召回的打分内核。
 * 分词=CJK 二元 bigram（与 FULLTEXT ngram 同粒度，孤立单字退化为一元）+ 拉丁/数字小写词；
 * 标题词条权重 ×2（标题命中比正文命中更能表达主题相关）。
 *
 * <p>打分采用标准 BM25（k1=1.2, b=0.75），并做 0~1 口径校准：
 * {@code score = min(1, bm25 / (Σidf × 1.8))}——1.8≈(k1+1)/k1，即所有查询词
 * 在平均长度文档上完全饱和的理论上限，避免按命中最大值归一带来的"第一名恒 1.0"膨胀。</p>
 */
public final class Bm25Index {

    private static final double K1 = 1.2d;
    private static final double B = 0.75d;
    /** 单词贡献上限系数：(k1+1)/k1，用于绝对分数校准。 */
    private static final double MAX_PER_TERM = (K1 + 1) / K1;

    /** 索引文档：content 为完整原文（供命中后取摘要，无需回库）。 */
    public record Doc(String docId, String title, Integer pageNo, String content) {
    }

    /** 命中：doc + 校准分（0~1，已按 enabledDocs 过滤、按分数降序截断）。 */
    public record Hit(Doc doc, double score) {
    }

    private static final Bm25Index EMPTY = new Bm25Index(List.of());

    private final List<Doc> docs;
    private final int[] docLen;
    private final double avgLen;
    /** term → 倒排表（docIdx 与 tf 平行数组，按 docIdx 升序）。 */
    private final Map<String, Postings> postings;

    private record Postings(int[] docIdx, short[] tf) {
    }

    public Bm25Index(List<Doc> docs) {
        this.docs = List.copyOf(docs);
        int n = docs.size();
        this.docLen = new int[n];
        var builder = new HashMap<String, List<int[]>>();
        var lens = new int[n];
        for (int d = 0; d < n; d++) {
            Doc doc = docs.get(d);
            Map<String, Integer> tf = termFrequencies(doc);
            lens[d] = tf.values().stream().mapToInt(Integer::intValue).sum();
            for (Map.Entry<String, Integer> e : tf.entrySet()) {
                builder.computeIfAbsent(e.getKey(), k -> new ArrayList<>())
                        .add(new int[]{d, e.getValue()});
            }
        }
        // 压缩为平行原始数组，查询路径零装箱
        Map<String, Postings> compact = new HashMap<>(builder.size() * 2);
        for (Map.Entry<String, List<int[]>> e : builder.entrySet()) {
            List<int[]> list = e.getValue();
            int[] idx = new int[list.size()];
            short[] tf = new short[list.size()];
            for (int i = 0; i < list.size(); i++) {
                idx[i] = list.get(i)[0];
                tf[i] = (short) list.get(i)[1];
            }
            compact.put(e.getKey(), new Postings(idx, tf));
        }
        this.postings = compact;
        long total = 0;
        for (int l : lens) {
            total += l;
        }
        this.avgLen = n == 0 ? 1d : Math.max(1d, (double) total / n);
        System.arraycopy(lens, 0, docLen, 0, n);
    }

    public static Bm25Index empty() {
        return EMPTY;
    }

    public int size() {
        return docs.size();
    }

    /**
     * BM25 检索。
     *
     * @param enabledDocs 允许召回的 docId（知识库开关实时过滤）；null = 不过滤
     */
    public List<Hit> search(String query, int topK, Predicate<String> enabledDocs) {
        var terms = tokenize(query);
        if (terms.isEmpty() || docs.isEmpty()) {
            return List.of();
        }
        var scores = new HashMap<Integer, Double>();
        double idfSum = 0;
        for (String term : new LinkedHashSet<>(terms)) {
            Postings p = postings.get(term);
            if (p == null) {
                continue;
            }
            double idf = Math.log(1d + (docs.size() - p.docIdx().length + 0.5d)
                    / (p.docIdx().length + 0.5d));
            idfSum += idf;
            for (int i = 0; i < p.docIdx().length; i++) {
                int d = p.docIdx()[i];
                if (enabledDocs != null && !enabledDocs.test(docs.get(d).docId())) {
                    continue;
                }
                double tf = p.tf()[i];
                double norm = 1 - B + B * docLen[d] / avgLen;
                scores.merge(d, idf * tf * (K1 + 1) / (tf + K1 * norm), Double::sum);
            }
        }
        if (scores.isEmpty() || idfSum <= 0) {
            return List.of();
        }
        double cap = idfSum * MAX_PER_TERM;
        var hits = new ArrayList<Hit>(scores.size());
        for (Map.Entry<Integer, Double> e : scores.entrySet()) {
            hits.add(new Hit(docs.get(e.getKey()), Math.min(1d, e.getValue() / cap)));
        }
        hits.sort((a, b2) -> Double.compare(b2.score(), a.score()));
        return hits.size() > topK ? hits.subList(0, topK) : hits;
    }

    /** 词条频率：标题词条 ×2（tf 直接加 2）+ 正文词条。 */
    private static Map<String, Integer> termFrequencies(Doc doc) {
        var tf = new HashMap<String, Integer>();
        for (String t : tokenize(doc.title())) {
            tf.merge(t, 2, Integer::sum);
        }
        for (String t : tokenize(doc.content())) {
            tf.merge(t, 1, Integer::sum);
        }
        return tf;
    }

    /**
     * CJK 连续段产出 bigram（段长 1 产出该字）；拉丁/数字连续段产出小写词。
     * 与 MySQL FULLTEXT ngram(2) 同粒度，中英混排均可直接传原文。
     */
    static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        var out = new ArrayList<String>();
        var cjk = new StringBuilder();
        var word = new StringBuilder();
        int len = text.length();
        for (int i = 0; i <= len; i++) {
            char c = i < len ? text.charAt(i) : ' ';
            if (isCjk(c)) {
                flushWord(word, out);
                cjk.append(c);
            } else if (Character.isLetterOrDigit(c)) {
                flushCjk(cjk, out);
                word.append(Character.toLowerCase(c));
            } else {
                flushCjk(cjk, out);
                flushWord(word, out);
            }
        }
        return out;
    }

    private static void flushCjk(StringBuilder cjk, List<String> out) {
        if (cjk.isEmpty()) {
            return;
        }
        if (cjk.length() == 1) {
            out.add(cjk.toString());
        } else {
            for (int i = 0; i < cjk.length() - 1; i++) {
                out.add(cjk.substring(i, i + 2));
            }
        }
        cjk.setLength(0);
    }

    private static void flushWord(StringBuilder word, List<String> out) {
        if (!word.isEmpty()) {
            out.add(word.toString());
            word.setLength(0);
        }
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)   // CJK 统一表意文字
                || (c >= 0x3400 && c <= 0x4DBF)   // 扩展 A
                || (c >= 0xF900 && c <= 0xFAFF);  // 兼容表意文字
    }
}
