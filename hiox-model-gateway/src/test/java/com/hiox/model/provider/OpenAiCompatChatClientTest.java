package com.hiox.model.provider;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** thinking 配置合入请求体：空配置不动、扁平/嵌套参数原样并入。 */
class OpenAiCompatChatClientTest {

    @Test
    void emptyThinkingLeavesBodyUntouched() {
        var body = Json.MAPPER.createObjectNode().put("model", "m1");
        OpenAiCompatChatClient.applyThinking(body, Map.of());
        OpenAiCompatChatClient.applyThinking(body, null);
        assertEquals(1, body.size());
    }

    @Test
    void flatKeysMergedAtTopLevel() {
        var body = Json.MAPPER.createObjectNode().put("model", "m1");
        OpenAiCompatChatClient.applyThinking(body, Map.of("reasoning_effort", "high"));
        assertEquals("high", body.path("reasoning_effort").asText());
        assertEquals("m1", body.path("model").asText(), "原有字段不受影响");
    }

    @Test
    void nestedThinkingObjectPreserved() {
        var body = Json.MAPPER.createObjectNode();
        OpenAiCompatChatClient.applyThinking(body, Map.of(
                "enable_thinking", true,
                "thinking", Map.of("type", "enabled", "effort", "medium")));
        assertEquals("enabled", body.path("thinking").path("type").asText());
        assertEquals("medium", body.path("thinking").path("effort").asText());
        assertTrue(body.has("enable_thinking"));
    }

    @Test
    void requestOverrideReplacesProviderThinking() {
        // 供应商配置开启思考；请求级覆盖关闭 —— 覆盖必须完全替代配置
        var providerThinking = Map.<String, Object>of(
                "thinking", Map.of("type", "enabled", "effort", "high"));
        var body = Json.MAPPER.createObjectNode();
        OpenAiCompatChatClient.applyThinking(body, providerThinking);
        assertEquals("enabled", body.path("thinking").path("type").asText());

        var override = Map.<String, Object>of("thinking", Map.of("type", "disabled"));
        var overridden = Json.MAPPER.<ObjectNode>valueToTree(providerThinking);
        OpenAiCompatChatClient.applyThinking(overridden, override);
        assertEquals("disabled", overridden.path("thinking").path("type").asText(),
                "请求级覆盖应替代供应商配置");
        assertFalse(overridden.path("thinking").hasNonNull("effort"), "配置中的 effort 不应残留");
    }

    @Test
    void thinkingBudget_appliedOnlyWhenThinkingEnabled() {
        // 思考已启用（body 带思考参数）→ 合入预算上限
        var body = Json.MAPPER.createObjectNode();
        OpenAiCompatChatClient.applyThinking(body, Map.of("thinking", Map.of("type", "enabled")));
        OpenAiCompatChatClient.applyThinkingBudget(body, Map.of("thinking", Map.of("type", "enabled")), 4096);
        assertEquals(4096, body.path("thinking_budget").asInt());

        // 显式 thinking_budget 已存在 → 不覆盖
        var explicit = Json.MAPPER.createObjectNode().put("thinking_budget", 2048);
        explicit.putObject("thinking").put("type", "enabled");
        OpenAiCompatChatClient.applyThinkingBudget(explicit, Map.of("thinking", Map.of("type", "enabled")), 4096);
        assertEquals(2048, explicit.path("thinking_budget").asInt(), "显式配置优先");

        // 思考未配置（body 无思考参数）→ 不附带预算（避免向 OpenAI 等误发未知参数）
        var noThinking = Json.MAPPER.createObjectNode();
        OpenAiCompatChatClient.applyThinkingBudget(noThinking, Map.of(), 4096);
        assertFalse(noThinking.has("thinking_budget"));

        // 预算非正 → 不附带
        var zeroBudget = Json.MAPPER.createObjectNode();
        zeroBudget.putObject("thinking").put("type", "enabled");
        OpenAiCompatChatClient.applyThinkingBudget(zeroBudget, Map.of("thinking", Map.of("type", "enabled")), 0);
        assertFalse(zeroBudget.has("thinking_budget"));
    }
}