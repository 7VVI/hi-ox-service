package com.hiox.server.service;

import java.util.concurrent.CompletableFuture;

/**
 * 会话标题编排接口：首个 turn 完成后触发。
 *
 * <ul>
 *   <li><b>同步兜底</b>：立即用现有策略（末位 provider，永不失败）落标题，保证标题立即可用；</li>
 *   <li><b>异步升级</b>：按 priority 升序逐家尝试（LLM 总结优先），每家独立熔断——
 *       连续失败打开熔断后直接跳过，标题滑落回兜底策略，冷却后放试探恢复；</li>
 *   <li>已持有标题的会话幂等跳过，不重复生成。</li>
 * </ul>
 */
public interface TitleService {

    /**
     * 首个 turn 完成后调用（幂等）。
     *
     * @return 标题升级任务；生产调用方可忽略，测试可等待
     */
    CompletableFuture<Void> onFirstTurnCompleted(String conversationId);

    /** 当前标题（未生成时为 null）。 */
    String titleOf(String conversationId);
}
