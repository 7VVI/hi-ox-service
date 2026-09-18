package com.hiox.model.chat;

import java.time.Duration;

/**
 * 统一模型客户端 SPI（扩展点）。一个 OpenAI 兼容实现即可覆盖主流厂商；
 * FailoverChain 本身也是本 SPI 的实现（装饰器），对上游完全透明。
 *
 * <p>契约：</p>
 * <ul>
 *   <li>stream() 立即返回 {@link ChatCallHandle}，事件通过 handler 异步派发；</li>
 *   <li>handler 收到的事件序列以 0..N 个增量开头，且最多出现一次
 *       {@link ChatEvent.Finish}；onComplete/onError 二者有且仅有一次、之后无任何回调；</li>
 *   <li>未产生任何事件前的失败必须可分类（ProviderFailure），供兜底链决策转移。</li>
 * </ul>
 */
public interface ChatModelClient extends com.hiox.common.spi.ExtensionPoint {

    ModelDescriptor descriptor();

    /** 有效上下文 token 窗口；组合客户端可返回保守上限，非正值表示未知。 */
    default int contextWindow() {
        return descriptor().contextWindow();
    }

    /**
     * @param firstTokenTimeout 首包超时；null 时用实现方默认值。
     *                          该超时同时被兜底链用作"何时放弃当前成员换下一家"的依据。
     */
    ChatCallHandle stream(ChatRequest request, Duration firstTokenTimeout, ChatStreamHandler handler);
}
