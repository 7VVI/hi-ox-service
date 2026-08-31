package com.hiox.agent.session;

import com.hiox.agent.dto.ClarifyOption;

import java.util.List;

/** 挂起中的澄清：引擎发完 ClarifyRequested 后保存，下一轮 CLARIFY_ANSWER 消费。 */
public record ClarifyPending(String question, List<ClarifyOption> options, boolean allowFreeText) {
}
