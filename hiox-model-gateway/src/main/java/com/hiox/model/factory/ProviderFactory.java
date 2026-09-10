package com.hiox.model.factory;

import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.failover.FailoverChain;
import com.hiox.model.provider.AnthropicMessagesChatClient;
import com.hiox.model.provider.OpenAiCompatChatClient;
import com.hiox.model.provider.OpenAiResponsesChatClient;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;

/** 由配置规格构建客户端与兜底链。 */
public final class ProviderFactory {

    private ProviderFactory() {
    }

    /**
     * @param props 按 priority 升序即期望的优先顺序（排序后即链序）
     * @return 可用的成员链；未配置 apiKey 的条目被剔除并告警
     */
    public static FailoverChain buildChain(List<OpenAiProviderProps> props) {
        List<FailoverChain.Member> members = props.stream()
                .filter(p -> p.getName() != null && p.getBaseUrl() != null)
                .filter(p -> {
                    String key = p.resolvedApiKey();
                    if (key == null || key.isBlank()) {
                        org.slf4j.LoggerFactory.getLogger(ProviderFactory.class)
                                .warn("[factory] provider '{}' 缺少 API Key，已从兜底链剔除", p.getName());
                        return false;
                    }
                    return true;
                })
                .sorted(Comparator.comparingInt(OpenAiProviderProps::getPriority))
                .map(p -> new FailoverChain.Member(buildClient(p)))
                .toList();
        if (members.isEmpty()) {
            throw new IllegalArgumentException("没有可用的模型供应商配置（检查 name/baseUrl/apiKey）");
        }
        return new FailoverChain(members);
    }

    public static ChatModelClient buildClient(OpenAiProviderProps p) {
        var spec = p.toSpec();
        ModelDescriptor descriptor = new ModelDescriptor(
                spec.name(), spec.contextWindow(), spec.multimodal(), true,
                parseTier(spec.costTier()), parseRole(spec.role()));
        // 按模型配置的 API 协议格式选择客户端实现（同一条兜底链可混搭不同协议的模型）
        return switch (spec.apiFormat() == null ? "OPENAI_CHAT_COMPLETIONS" : spec.apiFormat()) {
            case "ANTHROPIC", "ANTHROPIC_MESSAGES" -> new AnthropicMessagesChatClient(descriptor,
                    spec.baseUrl(), spec.apiKey(),
                    Duration.ofMillis(spec.firstTokenTimeoutMs()), Duration.ofMillis(spec.idleTimeoutMs()),
                    spec.thinking(), spec.thinkingBudget(), spec.maxOutputTokens());
            case "OPENAI_RESPONSES", "RESPONSES" -> new OpenAiResponsesChatClient(descriptor,
                    spec.baseUrl(), spec.apiKey(),
                    Duration.ofMillis(spec.firstTokenTimeoutMs()), Duration.ofMillis(spec.idleTimeoutMs()),
                    spec.thinking(), spec.thinkingBudget(), spec.maxOutputTokens());
            default -> new OpenAiCompatChatClient(descriptor,
                    spec.baseUrl(), spec.apiKey(),
                    Duration.ofMillis(spec.firstTokenTimeoutMs()), Duration.ofMillis(spec.idleTimeoutMs()),
                    spec.thinking(), spec.thinkingBudget(), spec.maxOutputTokens());
        };
    }

    private static ModelDescriptor.CostTier parseTier(String s) {
        try {
            return ModelDescriptor.CostTier.valueOf(s == null ? "MID" : s.toUpperCase());
        } catch (IllegalArgumentException e) {
            return ModelDescriptor.CostTier.MID;
        }
    }

    private static ModelDescriptor.Role parseRole(String s) {
        return "FALLBACK".equalsIgnoreCase(s) ? ModelDescriptor.Role.FALLBACK : ModelDescriptor.Role.NORMAL;
    }
}
