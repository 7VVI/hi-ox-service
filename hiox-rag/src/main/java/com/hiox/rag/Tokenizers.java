package com.hiox.rag;

import java.util.ArrayList;
import java.util.List;

/**
 * 检索分词口径（全模块唯一出处）：CJK→双字组(bigram)；拉丁/数字→小写词元。
 * 中文无分词器也能稳定匹配；关键词路（tsvector/倒排）与查询侧使用同一口径。
 */
public final class Tokenizers {

    private Tokenizers() {
    }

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
}