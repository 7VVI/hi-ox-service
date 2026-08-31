package com.hiox.common.spi;

/**
 * 扩展点标记接口（借鉴 deepseek-harness "Everything is a Plugin"）。
 * 内核只认扩展点，一切能力（模型客户端 / 联网搜索 / ASR / 工具 / 检索器）
 * 都必须实现某个 ExtensionPoint 并以 {@link Capability} 声明身份后注册进内核。
 */
public interface ExtensionPoint {
}
