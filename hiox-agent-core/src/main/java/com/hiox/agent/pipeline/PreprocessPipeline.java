package com.hiox.agent.pipeline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.List;

/**
 * 有序前置管道。单步异常被捕获：可继续的步骤记录后放行，
 * 不可继续的关键步骤失败时在 ctx 上标记 degrade（引擎转 TurnDegraded）。
 */
public final class PreprocessPipeline {

    private static final Logger log = LoggerFactory.getLogger(PreprocessPipeline.class);

    private final List<PreprocessStep> steps;

    public PreprocessPipeline(List<PreprocessStep> steps) {
        this.steps = steps.stream()
                .sorted(Comparator.comparingInt(PreprocessStep::order))
                .toList();
    }

    /**
     * @return false 表示关键步骤失败、本回合应走降级话术
     */
    public boolean process(PreprocessContext ctx) {
        for (PreprocessStep step : steps) {
            try {
                step.apply(ctx);
            } catch (RuntimeException e) {
                if (step.continueOnFailure()) {
                    log.warn("[pipeline] step '{}' failed (skipped): {}", step.name(), e.toString());
                } else {
                    log.error("[pipeline] critical step '{}' failed", step.name(), e);
                    ctx.attrs().put("criticalStepFailed", step.name());
                    return false;
                }
            }
        }
        return true;
    }
}
