package com.hiox.rag;

import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 词法混合检索器：CJK 双字组(bigram) + 拉丁词元 倒排计分，
 * score 归一到 0~1（覆盖度 × 命中密度），可跨源与向量分数比较。
 *
 * 这是"零外部依赖也开箱可用"的兜底检索器；配置 embedding 后再叠加
 * 向量 Retriever 实现，EvidencePrefetchStep 会自动归并两路结果。
 */
@Capability(com.hiox.agent.retrieve.Retriever.class)
public final class LexicalHybridRetriever implements com.hiox.agent.retrieve.Retriever {

    private static final Logger log = LoggerFactory.getLogger(LexicalHybridRetriever.class);

    private final ChunkStore store;

    public LexicalHybridRetriever(ChunkStore store) {
        this.store = store;
    }

    @Override
    public double lowScoreThreshold() {
        return 0.25d; // 词法信号弱于语义，阈值相应调低
    }

    @Override
    public List<RetrievedChunk> search(String query, int topK, Duration budget) {
        long deadline = System.nanoTime() + budget.toNanos();
        var qTerms = tokenize(query);
        if (qTerms.isEmpty()) {
            return List.of();
        }
        record Scored(Chunk c, double s) {
        }
        var scored = new ArrayList<Scored>();

        for (Chunk c : store.all()) {
            if (System.nanoTime() > deadline) {
                log.warn("[lexical] budget exceeded, truncated scan");
                break;
            }
            var docTerms = new HashMap<String, Integer>();
            for (String t : tokenize(c.text())) {
                docTerms.merge(t, 1, Integer::sum);
            }
            int hits = 0;
            int occur = 0;
            for (String qt : qTerms) {
                Integer n = docTerms.get(qt);
                if (n != null) {
                    hits++;
                    occur += n;
                }
            }
            if (hits == 0) {
                continue;
            }
            double coverage = (double) hits / qTerms.size();
            double density = Math.min(1.0d, occur / 8.0d);
            double score = 0.7d * coverage + 0.3d * density;
            scored.add(new Scored(c, score));
        }
        scored.sort((a, b) -> Double.compare(b.s(), a.s()));

        var out = new ArrayList<RetrievedChunk>(Math.min(topK, scored.size()));
        for (int i = 0; i < scored.size() && out.size() < topK; i++) {
            var s = scored.get(i);
            out.add(new RetrievedChunk(s.c().docId(), s.c().title(),
                    snippet(s.c().text(), query), s.c().pageNo(), round(s.s())));
        }
        return out;
    }

    /**
     * CJK→双字组；拉丁/数字→小写词元。中文无分词器也能稳定匹配。
     * 公开给存储层复用（tsvector 关键词路使用同一分词口径）。
     */
    public static List<String> tokenize(String text) {
        var out = new ArrayList<String>();
        StringBuilder latin = new StringBuilder();
        String prevCjk = null;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (isCjk(ch)) {
                if (latin.length() > 0) {
                    out.add(latin.toString().toLowerCase());
                    latin.setLength(0);
                }
                String cur = String.valueOf(ch);
                if (prevCjk != null) {
                    out.add(prevCjk + cur);
                }
                prevCjk = cur;
            } else if (Character.isLetterOrDigit(ch)) {
                prevCjk = null;
                latin.append(ch);
            } else {
                if (latin.length() > 0) {
                    out.add(latin.toString().toLowerCase());
                    latin.setLength(0);
                }
                prevCjk = null;
            }
        }
        if (latin.length() > 0) {
            out.add(latin.toString().toLowerCase());
        }
        return out;
    }

    private static boolean isCjk(char c) {
        Character.UnicodeBlock b = Character.UnicodeBlock.of(c);
        return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A;
    }

    /** 截取查询词首现位置附近的窗口，命中语境可见。 */
    private static String snippet(String text, String query) {
        String oneLine = text.replaceAll("\\s+", " ").trim();
        int at = -1;
        var terms = tokenize(query);
        if (!terms.isEmpty()) {
            at = oneLine.indexOf(terms.get(0));
            if (terms.size() > 1 && at < 0) {
                at = oneLine.indexOf(terms.get(terms.size() - 1));
            }
        }
        int from = Math.max(0, (at < 0 ? 0 : at) - 40);
        int to = Math.min(oneLine.length(), from + 260);
        String win = oneLine.substring(from, to);
        return (from > 0 ? "…" : "") + win + (to < oneLine.length() ? "…" : "");
    }

    private static double round(double v) {
        return Math.round(v * 1000d) / 1000d;
    }
}
