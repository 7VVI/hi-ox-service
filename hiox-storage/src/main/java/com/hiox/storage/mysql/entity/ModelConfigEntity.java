package com.hiox.storage.mysql.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * sys_model_config 行实体（后台模型管理，热生效）。
 * api_key 直存（内网后台），环境变量名入口已下线。
 */
@TableName("sys_model_config")
public class ModelConfigEntity {

    @TableId
    private String id;
    /** CHAT / EMBED */
    private String configType;
    private String name;
    @TableField("base_url")
    private String baseUrl;
    @TableField("api_key")
    private String apiKey;
    /** API 协议格式（OPENAI_CHAT_COMPLETIONS / ANTHROPIC_MESSAGES / OPENAI_RESPONSES）。 */
    @TableField("api_format")
    private String apiFormat;
    private Integer priority;
    private Boolean multimodal;
    @TableField("context_window")
    private Integer contextWindow;
    /** CHAT：最长输出 tokens（NULL=不限制）。 */
    @TableField("max_output_tokens")
    private Integer maxOutputTokens;
    private String role;
    @TableField("cost_tier")
    private String costTier;
    /** 思考参数 JSON 文本。 */
    @TableField("thinking_config")
    private String thinkingConfig;
    @TableField("thinking_budget")
    private Integer thinkingBudget;
    /** EMBED：向量维度。 */
    private Integer dims;
    private Boolean enabled;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getConfigType() { return configType; }
    public void setConfigType(String configType) { this.configType = configType; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getApiFormat() { return apiFormat; }
    public void setApiFormat(String apiFormat) { this.apiFormat = apiFormat; }
    public Integer getPriority() { return priority; }
    public void setPriority(Integer priority) { this.priority = priority; }
    public Boolean getMultimodal() { return multimodal; }
    public void setMultimodal(Boolean multimodal) { this.multimodal = multimodal; }
    public Integer getContextWindow() { return contextWindow; }
    public void setContextWindow(Integer contextWindow) { this.contextWindow = contextWindow; }
    public Integer getMaxOutputTokens() { return maxOutputTokens; }
    public void setMaxOutputTokens(Integer maxOutputTokens) { this.maxOutputTokens = maxOutputTokens; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public String getCostTier() { return costTier; }
    public void setCostTier(String costTier) { this.costTier = costTier; }
    public String getThinkingConfig() { return thinkingConfig; }
    public void setThinkingConfig(String thinkingConfig) { this.thinkingConfig = thinkingConfig; }
    public Integer getThinkingBudget() { return thinkingBudget; }
    public void setThinkingBudget(Integer thinkingBudget) { this.thinkingBudget = thinkingBudget; }
    public Integer getDims() { return dims; }
    public void setDims(Integer dims) { this.dims = dims; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
