package com.hiox.model.provider;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.ToolDeclaration;
import com.hiox.model.chat.sse.OpenAiResponsesAggregator;
import com.hiox.model.chat.sse.SseTranslator;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * OpenAI Responses 协议客户端（/responses，新一代 AGI 接口形态）。
 * 与 Chat Completions 的关键差异：
 * - system 走顶层 instructions；历史叫 input（消息内容块是 input_text/output_text）；
 * - 工具调用历史是独立的 function_call / function_call_output 条目（call_id 配对）；
 * - 工具声明顶层平铺 {type:"function", name, description, parameters}（无 function 包裹）；
 * - 上限字段是 max_output_tokens；工具参数 arguments 也是字符串。
 */
public final class OpenAiResponsesChatClient extends AbstractSseChatClient {

    public OpenAiResponsesChatClient(ModelDescriptor descriptor, String baseUrl, String apiKey,
                                     Duration firstTokenTimeout, Duration idleTimeout,
                                     Map<String, Object> thinking, int thinkingBudget,
                                     Integer defaultMaxTokens) {
        super(descriptor, baseUrl, apiKey, firstTokenTimeout, idleTimeout, thinking, thinkingBudget, defaultMaxTokens);
    }

    @Override
    protected String endpointUrl() {
        // base 配到根（如 https://api.openai.com）或已带 /v1 均可
        String base = baseUrl.endsWith("/v1") ? baseUrl : baseUrl + "/v1";
        return base + "/responses";
    }

    @Override
    protected SseTranslator newTranslator() {
        return new OpenAiResponsesAggregator();
    }

    @Override
    protected ObjectNode buildRequestBody(ChatRequest req) {
        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("model", descriptor.name());
        body.put("stream", true);
        body.put("store", false);
        body.put("temperature", req.temperature() == null ? 0.3d : req.temperature());

        Integer maxTokens = effectiveMaxTokens(req);
        if (maxTokens != null) {
            body.put("max_output_tokens", maxTokens.intValue());
        }

        // system 注入类消息（SYSTEM/SUMMARY/BRANCH_INFO 自定义消息）合并为 instructions
        String instructions = joinSystemText(req.messages());
        if (!instructions.isBlank()) {
            body.put("instructions", instructions);
        }

        ArrayNode input = body.putArray("input");
        List<AgentMessage> msgs = req.messages();
        for (int i = 0; i < msgs.size(); i++) {
            AgentMessage m = msgs.get(i);
            if (m.role() == AgentMessage.Role.SYSTEM || m.isCustom()) {
                continue; // 已并入 instructions
            }
            if (m.role() == AgentMessage.Role.ASSISTANT && m.toolUses() != null && !m.toolUses().isEmpty()) {
                if (!m.safeText().isEmpty()) {
                    input.add(assistantTextItem(m.safeText()));
                }
                for (AgentMessage.ToolUse u : m.toolUses()) {
                    ObjectNode call = input.addObject();
                    call.put("type", "function_call");
                    call.put("call_id", u.id());
                    call.put("name", u.name());
                    call.put("arguments", u.argsJson() == null ? "{}" : u.argsJson());
                }
                continue;
            }
            if (m.role() == AgentMessage.Role.TOOL) {
                ObjectNode out = input.addObject();
                out.put("type", "function_call_output");
                out.put("call_id", m.toolCallId());
                out.put("output", m.safeText());
                continue;
            }
            input.add(m.role() == AgentMessage.Role.USER ? userItem(m) : assistantTextItem(m.safeText()));
        }

        if (req.hasTools()) {
            ArrayNode tools = body.putArray("tools");
            for (ToolDeclaration d : req.tools()) {
                ObjectNode t = tools.addObject();
                t.put("type", "function");
                t.put("name", d.name());
                t.put("description", d.description() == null ? "" : d.description());
                JsonNode schema = d.parametersSchema();
                t.set("parameters", schema == null ? Json.MAPPER.createObjectNode() : schema);
            }
        }
        return body;
    }

    private ObjectNode userItem(AgentMessage m) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("role", "user");
        ArrayNode content = node.putArray("content");
        content.addObject().put("type", "input_text").put("text", m.safeText());
        return node;
    }

    private ObjectNode assistantTextItem(String text) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("role", "assistant");
        ArrayNode content = node.putArray("content");
        content.addObject().put("type", "output_text").put("text", text);
        return node;
    }
}
