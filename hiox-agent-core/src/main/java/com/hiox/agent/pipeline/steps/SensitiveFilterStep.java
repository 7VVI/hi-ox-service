package com.hiox.agent.pipeline.steps;

import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessStep;

/**
 * 输入侧敏感词过滤（P0 极简版：命中即掩码；生产接云审核 API 后替换实现，SPI 不变）。
 * 该步不可失败放行——审核接口超时按"暂不拦截"处理（continueOnFailure=true 语义反转场景，
 * 因此本类自身吞异常）。
 */
public class SensitiveFilterStep implements PreprocessStep {

    private static final String[] DEFAULT_WORDS = {"赌博", "诈骗", "枪支"};

    private volatile java.util.Set<String> words = new java.util.HashSet<>(java.util.Arrays.asList(DEFAULT_WORDS));

    /** 运营可热更新词库。 */
    public void replaceWords(java.util.Collection<String> newWords) {
        this.words = new java.util.HashSet<>(newWords);
    }

    @Override
    public String name() {
        return "sensitive-filter";
    }

    @Override
    public int order() {
        return 20;
    }

    @Override
    public void apply(PreprocessContext ctx) {
        String t = ctx.workingText();
        StringBuilder hit = new StringBuilder();
        for (String w : words) {
            if (t.contains(w)) {
                t = t.replace(w, "*".repeat(w.length()));
                hit.append(w).append(',');
            }
        }
        if (hit.length() > 0) {
            ctx.attrs().put("sensitiveHits", hit.substring(0, hit.length() - 1));
        }
        ctx.setWorkingText(t);
    }
}
