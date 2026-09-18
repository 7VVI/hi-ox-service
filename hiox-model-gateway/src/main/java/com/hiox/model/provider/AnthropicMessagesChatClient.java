package com.hiox.model.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.ToolDeclaration;
import com.hiox.model.chat.sse.AnthropicStreamAggregator;
import com.hiox.model.chat.sse.SseTranslator;

import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Anthropic Messages 协议客户端（/v1/messages，Claude 系）。
 * 与 OpenAI 系的关键差异：
 * - system 不是消息角色，而是顶层 system 字段（数组化文本）；
 * - 工具结果以 user 消息的 tool_result 内容块回传（连续多条聚合进同一 user 消息）；
 * - assistant 的工具调用是 content 里的 tool_use 块（arguments 为对象而非字符串）；
 * - max_tokens 必填；thinking 启用时不可传 temperature，budget 用 thinking_budget。
 */
public final class AnthropicMessagesChatClient extends AbstractSseChatClient {

    private static final int DEFAULT_MAX_TOKENS = 4096;

    public AnthropicMessagesChatClient(ModelDescriptor descriptor, String baseUrl, String apiKey,
                                       Duration firstTokenTimeout, Duration idleTimeout,
                                       Map<String, Object> thinking, int thinkingBudget,
                                       Integer defaultMaxTokens) {
        super(descriptor, baseUrl, apiKey, firstTokenTimeout, idleTimeout, thinking, thinkingBudget, defaultMaxTokens);
    }

    @Override
    protected String endpointUrl() {
        // base 配到根（如 https://api.anthropic.com）或已带 /v1 均可
        String base = baseUrl.endsWith("/v1") ? baseUrl : baseUrl + "/v1";
        return base + "/messages";
    }

    @Override
    protected void applyProtocolHeaders(HttpRequest.Builder builder) {
        builder.header("x-api-key", apiKey);
        builder.header("anthropic-version", "2023-06-01");
    }

    @Override
    protected SseTranslator newTranslator() {
        return new AnthropicStreamAggregator();
    }

    @Override
    protected ObjectNode buildRequestBody(ChatRequest req) {
        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("model", descriptor.name());
        body.put("stream", true);

        // system 注入类消息（SYSTEM/SUMMARY/BRANCH_INFO 自定义消息）合并为顶层 system
        String system = joinSystemText(req.messages());
        if (!system.isBlank()) {
            body.put("system", system);
        }

        Integer maxTokens = effectiveMaxTokens(req);
        int limit = maxTokens == null ? DEFAULT_MAX_TOKENS : maxTokens;
        boolean thinkingEnabled = applyThinking(body, req, thinking, thinkingBudget, limit);
        body.put("max_tokens", limit);
        if (!thinkingEnabled) {
            body.put("temperature", req.temperature() == null ? 0.3d : req.temperature());
        }

        ArrayNode messages = body.putArray("messages");
        List<AgentMessage> msgs = req.messages();
        for (int i = 0; i < msgs.size(); i++) {
            AgentMessage m = msgs.get(i);
            if (m.role() == AgentMessage.Role.SYSTEM || m.isCustom()) {
                continue; // 已并入 system
            }
            if (m.role() == AgentMessage.Role.TOOL) {
                // 连续 tool 结果聚合进同一 user 消息的多个 tool_result 块
                ArrayNode content = Json.MAPPER.createArrayNode();
                content.add(toolResultBlock(m));
                while (i + 1 < msgs.size() && msgs.get(i + 1).role() == AgentMessage.Role.TOOL) {
                    content.add(toolResultBlock(msgs.get(++i)));
                }
                ObjectNode user = messages.addObject();
                user.put("role", "user");
                user.set("content", content);
                continue;
            }
            messages.add(toProtocolMessage(m));
        }

        if (req.hasTools()) {
            ArrayNode tools = body.putArray("tools");
            for (ToolDeclaration d : req.tools()) {
                ObjectNode t = tools.addObject();
                t.put("name", d.name());
                t.put("description", d.description() == null ? "" : d.description());
                JsonNode schema = d.parametersSchema();
                t.set("input_schema", schema == null ? Json.MAPPER.createObjectNode() : schema);
            }
        }
        return body;
    }

    /**
     * 思考参数翻译：配置形状 {thinking:{type:enabled|disabled}}（与 OpenAI 系配置同形）→
     * Anthropic 顶层 thinking:{type:enabled, budget_tokens:N}。返回是否启用了思考
     * （Anthropic 规定思考开启时不允许 temperature）。
     */
    private static boolean applyThinking(ObjectNode body, ChatRequest req,
                                         Map<String, Object> thinking, int thinkingBudget, int outputLimit) {
        Map<String, Object> effective = req.thinkingOverride() != null ? req.thinkingOverride() : thinking;
        if (effective == null || effective.isEmpty() || outputLimit < 1280) {
            return false;
        }
        Object inner = effective.get("thinking");
        boolean enabled = inner instanceof Map<?, ?> m
                && "enabled".equalsIgnoreCase(String.valueOf(m.get("type")));
        if (!enabled) {
            return false;
        }
        // 至少给终答预留 256 tokens；思考预算不能扩大上下文管理器的输出上限。
        int budget = Math.min(Math.max(thinkingBudget > 0 ? thinkingBudget : 4096, 1024), outputLimit - 256);
        body.putObject("thinking").put("type", "enabled").put("budget_tokens", budget);
        return true;
    }

    private ObjectNode toolResultBlock(AgentMessage m) {
        ObjectNode block = Json.MAPPER.createObjectNode();
        block.put("type", "tool_result");
        block.put("tool_use_id", m.toolCallId());
        block.put("content", m.safeText());
        return block;
    }

    private ObjectNode toProtocolMessage(AgentMessage m) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        if (m.role() == AgentMessage.Role.USER) {
            node.put("role", "user");
            ArrayNode content = node.putArray("content");
            content.addObject().put("type", "text").put("text", m.safeText());
            return node;
        }
        // ASSISTANT：text 块 + tool_use 块（input 为对象）
        node.put("role", "assistant");
        ArrayNode content = node.putArray("content");
        if (!m.safeText().isEmpty()) {
            content.addObject().put("type", "text").put("text", m.safeText());
        }
        if (m.toolUses() != null) {
            for (AgentMessage.ToolUse u : m.toolUses()) {
                ObjectNode block = content.addObject();
                block.put("type", "tool_use");
                block.put("id", u.id());
                block.put("name", u.name());
                JsonNode input = parseArgs(u.argsJson());
                block.set("input", input);
            }
        }
        return node;
    }

    private static JsonNode parseArgs(String argsJson) {
        try {
            return Json.MAPPER.readTree(argsJson == null || argsJson.isBlank() ? "{}" : argsJson);
        } catch (Exception e) {
            return Json.MAPPER.createObjectNode();
        }
    }
}
