package com.hiox.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.common.spi.ExtensionPoint;

/**
 * 内置工具 SPI（本身也是扩展点——第三方可以新增工具而不改内核）。
 *
 * 实现约定：
 * - execute 抛出的任何异常都会被沙箱翻译成失败观察回灌模型，不会打断回合；
 * - 返回的 attachment 只允许引用 DB 白名单资源（防幻觉链接，架构文档 §12）；
 * - 参数校验在沙箱层统一做（required/枚举），实现里只需要处理业务。
 */
public interface Tool extends ExtensionPoint {

    ToolSpec spec();

    /**
     * @param args 已经过 JSON Schema 必填校验的参数树
     */
    ToolResult execute(ToolContext ctx, JsonNode args) throws Exception;
}
