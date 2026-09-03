package com.hiox.agent.title;

import com.hiox.common.spi.Capability;
import com.hiox.common.spi.ExtensionPoint;

import java.time.Duration;

/**
 * 会话标题生成扩展点。编排器按 priority 升序尝试（数字小者优先），
 * 首个成功者生效；约定 priority 最大的实现为"现有兜底策略"（永不失败），
 * 其余（LLM 总结等）失败由熔断器滑落回兜底。
 */
public interface TitleGenerator extends ExtensionPoint {

    String name();

    /** 依赖是否齐备（如 LLM key）；false 时被编排器跳过。 */
    default boolean configured() {
        return true;
    }

    /**
     * @param firstTurnText 首个 turn 的用户消息文本（已截断的预览）
     * @param timeout       超时预算；实现应在到期前后及时返回
     * @return 标题文本；失败抛异常交由编排器熔断并切换下一家
     */
    String generateTitle(String firstTurnText, Duration timeout) throws Exception;

    /** 供编排器读取 {@link Capability#priority()} 的缺省兜底。 */
    static int priorityOf(TitleGenerator p) {
        var cap = p.getClass().getAnnotation(Capability.class);
        return cap == null ? 100 : cap.priority();
    }
}