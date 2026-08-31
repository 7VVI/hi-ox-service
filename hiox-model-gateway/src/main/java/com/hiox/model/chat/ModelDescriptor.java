package com.hiox.model.chat;

/**
 * 模型能力描述。FailoverChain 据此排序、判别视觉能力与兜底角色。
 *
 * @param name           对外统一名称（同时是请求里的 model 字段，除非另有 override）
 * @param contextWindow  上下文 token 窗口
 * @param supportsVision 是否支持图片输入（多模态）
 * @param supportsTools  是否支持 function calling
 * @param costTier       成本档位（LOW 承担改写/摘要等廉价任务）
 * @param role           NORMAL 主力 / FALLBACK 兜底
 */
public record ModelDescriptor(
        String name,
        int contextWindow,
        boolean supportsVision,
        boolean supportsTools,
        CostTier costTier,
        Role role) {

    public enum CostTier {LOW, MID, HIGH}

    public enum Role {NORMAL, FALLBACK}

    public static ModelDescriptor of(String name) {
        return new ModelDescriptor(name, 32_768, false, true, CostTier.MID, Role.NORMAL);
    }
}
