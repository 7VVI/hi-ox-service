package com.hiox.model.provider;

import com.hiox.common.Json;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
        assertFalse(body.has("enable_thinking") == false);
    }
}