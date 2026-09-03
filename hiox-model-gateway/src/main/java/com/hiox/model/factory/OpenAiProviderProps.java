package com.hiox.model.factory;

import java.util.Map;

/**
 * 模型供应商配置（由 server 模块从 yaml 松散绑定填充）。
 * apiKeyEnv 为环境变量名，运行时解析；两者都空则该成员视为未配置跳过。
 */
public class OpenAiProviderProps {

    private String name;
    private String baseUrl;
    private String apiKey;
    private String apiKeyEnv;
    private int priority = 100;
    private boolean multimodal = false;
    private int contextWindow = 32_768;
    /** NORMAL | FALLBACK —— FALLBACK 即"兜底模型"，排在链尾且必须是支持 function calling 的稳定型号 */
    private String role = "NORMAL";
    private String costTier = "MID";
    private long firstTokenTimeoutMs = 8000;
    private long idleTimeoutMs = 30_000;
    /** 思考/推理参数（不同模型协议不同）：原样合入请求体，如 reasoning_effort、thinking.effort。 */
    private Map<String, Object> thinking = Map.of();
    /** 思考 token 预算上限：仅当 thinking 配置非空（思考已启用）时以 thinking_budget 合入请求体；默认 4096。 */
    private int thinkingBudget = 4096;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getApiKeyEnv() { return apiKeyEnv; }
    public void setApiKeyEnv(String apiKeyEnv) { this.apiKeyEnv = apiKeyEnv; }
    public int getPriority() { return priority; }
    public void setPriority(int priority) { this.priority = priority; }
    public boolean isMultimodal() { return multimodal; }
    public void setMultimodal(boolean multimodal) { this.multimodal = multimodal; }
    public int getContextWindow() { return contextWindow; }
    public void setContextWindow(int contextWindow) { this.contextWindow = contextWindow; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public String getCostTier() { return costTier; }
    public void setCostTier(String costTier) { this.costTier = costTier; }
    public long getFirstTokenTimeoutMs() { return firstTokenTimeoutMs; }
    public void setFirstTokenTimeoutMs(long firstTokenTimeoutMs) { this.firstTokenTimeoutMs = firstTokenTimeoutMs; }
    public long getIdleTimeoutMs() { return idleTimeoutMs; }
    public void setIdleTimeoutMs(long idleTimeoutMs) { this.idleTimeoutMs = idleTimeoutMs; }
    public Map<String, Object> getThinking() { return thinking; }
    public void setThinking(Map<String, Object> thinking) {
        this.thinking = thinking == null ? Map.of() : thinking;
    }
    public int getThinkingBudget() { return thinkingBudget; }
    public void setThinkingBudget(int thinkingBudget) { this.thinkingBudget = thinkingBudget; }

    public String resolvedApiKey(java.util.function.Function<String, String> envLookup) {
        if (apiKey != null && !apiKey.isBlank()) {
            return apiKey;
        }
        return apiKeyEnv == null ? null : envLookup.apply(apiKeyEnv);
    }

    public ModelSpec toSpec(String resolvedKey) {
        return new ModelSpec(name, baseUrl, resolvedKey, priority, multimodal, contextWindow,
                role, costTier, firstTokenTimeoutMs, idleTimeoutMs, thinking, thinkingBudget);
    }

    /** 不可变的最终规格。 */
    public record ModelSpec(String name, String baseUrl, String apiKey, int priority, boolean multimodal,
                            int contextWindow, String role, String costTier,
                            long firstTokenTimeoutMs, long idleTimeoutMs,
                            Map<String, Object> thinking, int thinkingBudget) {
    }
}
