package com.hiox.model.provider;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.ToolDeclaration;
import com.hiox.model.chat.sse.OpenAiStreamAggregator;
import com.hiox.model.chat.sse.SseTranslator;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * OpenAI Chat Completions 协议客户端（/chat/completions）。
 * 通义(qwen) / DeepSeek / Kimi / GLM / OpenAI 全部走这一个实现，
 * 差异只在 baseUrl + apiKey + model 名称。
 * HTTP/看门狗/事件派发等公共机制在 {@link AbstractSseChatClient}。
 */
public final class OpenAiCompatChatClient extends AbstractSseChatClient {

    public OpenAiCompatChatClient(ModelDescriptor descriptor, String baseUrl, String apiKey,
                                  Duration firstTokenTimeout, Duration idleTimeout) {
        this(descriptor, baseUrl, apiKey, firstTokenTimeout, idleTimeout, Map.of(), 4096, null);
    }

    public OpenAiCompatChatClient(ModelDescriptor descriptor, String baseUrl, String apiKey,
                                  Duration firstTokenTimeout, Duration idleTimeout,
                                  Map<String, Object> thinking) {
        this(descriptor, baseUrl, apiKey, firstTokenTimeout, idleTimeout, thinking, 4096, null);
    }

    public OpenAiCompatChatClient(ModelDescriptor descriptor, String baseUrl, String apiKey,
                                  Duration firstTokenTimeout, Duration idleTimeout,
                                  Map<String, Object> thinking, int thinkingBudget) {
        this(descriptor, baseUrl, apiKey, firstTokenTimeout, idleTimeout, thinking, thinkingBudget, null);
    }

    public OpenAiCompatChatClient(ModelDescriptor descriptor, String baseUrl, String apiKey,
                                  Duration firstTokenTimeout, Duration idleTimeout,
                                  Map<String, Object> thinking, int thinkingBudget,
                                  Integer defaultMaxTokens) {
        super(descriptor, baseUrl, apiKey, firstTokenTimeout, idleTimeout, thinking, thinkingBudget, defaultMaxTokens);
    }

    @Override
    protected String endpointUrl() {
        return baseUrl + "/chat/completions";
    }

    @Override
    protected SseTranslator newTranslator() {
        return new OpenAiStreamAggregator();
    }

    @Override
    protected ObjectNode buildRequestBody(ChatRequest req) {
        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("model", descriptor.name());
        body.put("stream", true);
        body.putObject("stream_options").put("include_usage", true);
        body.put("temperature", req.temperature() == null ? 0.3d : req.temperature());
        // 「模型管理」配置的模型级最长输出优先（max_tokens 只是上限，不影响实际停止）；
        // 未配置时用调用方请求值（主回合 2048 / 标题 128 等内置预算）
        Integer maxTokens = effectiveMaxTokens(req);
        if (maxTokens != null) {
            body.put("max_tokens", maxTokens.intValue());
        }
        // 按调用覆盖：请求自带 thinking 参数时完全替代供应商配置（如标题调用关闭思考）；
        // 覆盖时思考已按需禁用，不再附带预算
        if (req.thinkingOverride() != null) {
            applyThinking(body, req.thinkingOverride());
        } else {
            applyThinking(body, thinking);
            applyThinkingBudget(body, thinking, thinkingBudget);
        }
        ArrayNode messages = body.putArray("messages");
        for (AgentMessage m : req.messages()) {
            messages.add(toProtocolMessage(m));
        }
        if (req.hasTools()) {
            ArrayNode tools = body.putArray("tools");
            for (ToolDeclaration d : req.tools()) {
                ObjectNode t = tools.addObject();
                t.put("type", "function");
                ObjectNode fn = t.putObject("function");
                fn.put("name", d.name());
                fn.put("description", d.description() == null ? "" : d.description());
                fn.set("parameters", d.parametersSchema());
            }
        }
        return body;
    }

    /**
     * 供应商侧思考/推理参数合入：配置里的 thinking 子树按原样并入请求体顶层。
     * 各厂商参数形状不一（OpenAI reasoning_effort、通义 enable_thinking/thinking.effort、
     * 智谱 thinking.type），由配置按模型逐一书写，代码无需感知厂商差异。
     */
    static void applyThinking(ObjectNode body, Map<String, Object> thinking) {
        if (thinking == null || thinking.isEmpty()) {
            return;
        }
        ObjectNode extra = Json.MAPPER.valueToTree(thinking);
        body.setAll(extra);
    }

    /**
     * 思考预算上限：仅当思考已启用（thinking 配置非空，即请求体带有思考参数）时，
     * 以顶层 {@code thinking_budget} 下发；body 已有显式 thinking_budget 时以显式为准。
     * 未配置思考参数的供应商不附带该字段——避免对不识别此参数的厂商（如 OpenAI 系）误发。
     */
    static void applyThinkingBudget(ObjectNode body, Map<String, Object> thinking, int thinkingBudget) {
        if (thinking == null || thinking.isEmpty() || thinkingBudget <= 0) {
            return;
        }
        if (!body.has("thinking_budget")) {
            body.put("thinking_budget", thinkingBudget);
        }
    }

    private ObjectNode toProtocolMessage(AgentMessage m) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        boolean visionContent = m.role() == AgentMessage.Role.USER && m.imageUrls() != null && !m.imageUrls().isEmpty();

        if (m.role() == AgentMessage.Role.TOOL) {
            node.put("role", "tool");
            node.put("tool_call_id", m.toolCallId());
            node.put("content", m.safeText());
            return node;
        }
        // 自定义消息（压缩摘要/分支信息）以 system 角色注入，Chat Completions 无独立 system 数组
        node.put("role", switch (m.role()) {
            case SYSTEM, SUMMARY, BRANCH_INFO -> "system";
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case TOOL -> "tool";
        });
        if (visionContent) {
            ArrayNode parts = node.putArray("content");
            parts.addObject().put("type", "text").put("text", m.safeText());
            for (String url : m.imageUrls()) {
                parts.addObject().put("type", "image_url")
                        .putObject("image_url").put("url", url);
            }
        } else if (m.role() == AgentMessage.Role.ASSISTANT
                && m.toolUses() != null && !m.toolUses().isEmpty()) {
            // 协议要求：带 tool_calls 的 assistant 消息 content 为 null（OpenAI/DeepSeek 均如此；
            // 空字符串会被部分供应商的消息校验直接拒绝）
            node.putNull("content");
        } else {
            node.put("content", m.safeText());
        }
        if (m.role() == AgentMessage.Role.ASSISTANT && m.toolUses() != null && !m.toolUses().isEmpty()) {
            ArrayNode calls = node.putArray("tool_calls");
            for (AgentMessage.ToolUse u : m.toolUses()) {
                ObjectNode c = calls.addObject();
                c.put("id", u.id());
                c.put("type", "function");
                c.putObject("function")
                        .put("name", u.name())
                        .put("arguments", u.argsJson() == null ? "{}" : u.argsJson());
            }
        }
        return node;
    }
}
