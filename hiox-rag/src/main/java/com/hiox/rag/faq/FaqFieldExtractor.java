package com.hiox.rag.faq;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FAQ 结构化字段抽取（规则版，约 400 条数据足够）：
 * 型号、错误码/提示语、问题类型分类。
 */
public final class FaqFieldExtractor {

    /** 型号：字母+数字组合，如 HD-310、M300、L10、S3、V1.3 */
    private static final Pattern MODEL =
            Pattern.compile("\\b[A-Z]{1,5}-?\\d{2,4}[A-Za-z]*\\b|\\b[VLMS]\\d+(?:\\.\\d+)?\\b");

    /** 错误码/提示语：引号内的内容 */
    private static final Pattern QUOTED = Pattern.compile("[“\"]([^”\"]{2,20})[”\"]");

    public static void enrich(FaqEntry e) {
        String full = e.getQuestion() + " " + e.getAnswer();
        e.setModels(extract(MODEL, full));
        e.setErrorCodes(extract(QUOTED, full));
        e.setProblemType(classifyType(full));
    }

    private static List<String> extract(Pattern p, String text) {
        Set<String> set = new LinkedHashSet<>();
        Matcher m = p.matcher(text);
        while (m.find()) {
            set.add(m.group(1) != null ? m.group(1) : m.group());
        }
        return new ArrayList<>(set);
    }

    private static String classifyType(String full) {
        if (full.matches(".*(注册码|授权|过期|激活).*")) {
            return "AUTH";
        }
        if (full.matches(".*(连接|连不上|掉线|网络|热点).*")) {
            return "CONNECT";
        }
        if (full.matches(".*(导出|导入|数据|文件).*")) {
            return "DATA";
        }
        if (full.matches(".*(硬件|电池|螺旋桨|屏幕|天线).*")) {
            return "HARDWARE";
        }
        return "OPERATE";
    }

    private FaqFieldExtractor() {
    }
}