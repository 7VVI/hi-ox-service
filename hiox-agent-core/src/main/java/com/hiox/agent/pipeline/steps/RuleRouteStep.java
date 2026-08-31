package com.hiox.agent.pipeline.steps;

import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.pipeline.PreprocessStep;
import com.hiox.agent.pipeline.RouterDecision;

/** 规则路由（P0）：命中人工关键词直转坐席。order=40 */
public class RuleRouteStep implements PreprocessStep {

    private static final String[] HUMAN_KEYWORDS =
            {"转人工", "人工客服", "投诉", "退款", "退货", "售后电话", "客服经理", "找你们领导"};

    @Override
    public String name() {
        return "rule-route";
    }

    @Override
    public int order() {
        return 40;
    }

    @Override
    public void apply(PreprocessContext ctx) {
        for (String k : HUMAN_KEYWORDS) {
            if (ctx.workingText().contains(k)) {
                ctx.setRoute(RouterDecision.HUMAN_FASTPATH);
                ctx.attrs().put("routeReason", "keyword:" + k);
                return;
            }
        }
    }
}
