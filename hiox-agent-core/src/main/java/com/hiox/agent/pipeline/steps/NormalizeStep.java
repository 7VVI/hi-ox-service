package com.hiox.agent.pipeline.steps;

import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessStep;

public class NormalizeStep implements PreprocessStep {
    @Override
    public String name() { return "normalize"; }

    @Override
    public int order() { return 10; }

    @Override
    public void apply(PreprocessContext context) {
        // 路径、代码缩进和末尾约束不可在预算治理之前被静默改写或截掉。
        context.setWorkingText(context.rawText.strip());
    }
}
