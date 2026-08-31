package com.hiox.agent.pipeline.steps;

import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessStep;

/** 规范化：去首尾空白、压内部连续空白、限长。order=10 */
public class NormalizeStep implements PreprocessStep {

    private final int maxLen;

    public NormalizeStep(int maxLen) {
        this.maxLen = maxLen;
    }

    public NormalizeStep() {
        this(2000);
    }

    @Override
    public String name() {
        return "normalize";
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public void apply(PreprocessContext ctx) {
        String t = ctx.rawText.replaceAll("\\s+", " ").trim();
        if (t.length() > maxLen) {
            t = t.substring(0, maxLen);
            ctx.attrs().put("truncated", true);
        }
        ctx.setWorkingText(t);
    }
}
