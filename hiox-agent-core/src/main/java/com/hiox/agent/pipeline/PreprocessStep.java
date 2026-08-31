package com.hiox.agent.pipeline;

/**
 * 前置处理步骤 SPI。实现类通过构造器注入依赖并以 @Capability 注册。
 * order 小者先执行；continueOnFailure=false 的步骤失败将触发回合快速降级。
 */
public interface PreprocessStep extends com.hiox.common.spi.ExtensionPoint {

    String name();

    int order();

    default boolean continueOnFailure() {
        return true;
    }

    void apply(PreprocessContext ctx);
}
