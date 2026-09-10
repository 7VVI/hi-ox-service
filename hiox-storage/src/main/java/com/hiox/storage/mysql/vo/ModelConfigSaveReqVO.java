package com.hiox.storage.mysql.vo;

import java.util.Map;

/** 模型配置保存请求 VO。apiKey 提交掩码（****结尾）或空 = 保留原密钥。 */
public record ModelConfigSaveReqVO(
        String id,
        String configType,
        String name,
        String baseUrl,
        String apiKey,
        String apiFormat,
        Integer priority,
        Boolean multimodal,
        Integer contextWindow,
        Integer maxOutputTokens,
        String role,
        String costTier,
        Map<String, Object> thinking,
        Integer thinkingBudget,
        Integer dims,
        Boolean enabled) {
}
