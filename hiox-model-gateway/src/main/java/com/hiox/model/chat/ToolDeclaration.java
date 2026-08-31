package com.hiox.model.chat;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 提供给模型的工具声明。jsonSchema 是 JSON Schema 形式的参数定义
 * （由 {@code com.hiox.agent.tool.ToolRegistry} 从 ToolSpec 转换而来）。
 */
public record ToolDeclaration(String name, String description, JsonNode parametersSchema) {
}
