package com.hiox.storage.mysql.vo;

/** 模型配置行 VO（列表展示；apiKey 已打码）。 */
public record ModelConfigVO(
        String id,
        String configType,
        String name,
        String baseUrl,
        String apiKeyMasked,
        String apiFormat,
        int priority,
        boolean multimodal,
        int contextWindow,
        Integer maxOutputTokens,
        String role,
        String costTier,
        String thinkingConfig,
        int thinkingBudget,
        int dims,
        boolean enabled) {
}
