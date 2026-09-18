package com.hiox.model.provider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AbstractSseChatClientTest {

    @Test
    void providerDefaultsCannotExpandReservedOutputTokens() {
        var descriptor = com.hiox.model.chat.ModelDescriptor.of("budget-test");
        var timeout = java.time.Duration.ofSeconds(1);
        var request = new com.hiox.model.chat.ChatRequest(List.of(), List.of(), 0.3, 2048);
        var clients = List.of(
                new OpenAiCompatChatClient(descriptor, "http://localhost", "", timeout, timeout, java.util.Map.of(), 4096, 16_384),
                new OpenAiResponsesChatClient(descriptor, "http://localhost", "", timeout, timeout, java.util.Map.of(), 4096, 16_384),
                new AnthropicMessagesChatClient(descriptor, "http://localhost", "", timeout, timeout,
                        java.util.Map.of("thinking", java.util.Map.of("type", "enabled")), 8192, 16_384));
        for (var client : clients) {
            var body = client.buildRequestBody(request);
            String field = client instanceof OpenAiResponsesChatClient ? "max_output_tokens" : "max_tokens";
            assertEquals(2048, body.path(field).asInt());
        }
        var anthropic = clients.getLast();
        assertTrue(anthropic.buildRequestBody(request).path("thinking").path("budget_tokens").asInt() < 2048);
        var shortRequest = new com.hiox.model.chat.ChatRequest(List.of(), List.of(), 0.3, 512);
        var shortBody = anthropic.buildRequestBody(shortRequest);
        assertEquals(512, shortBody.path("max_tokens").asInt());
        assertFalse(shortBody.has("thinking"));
        var capped = new OpenAiCompatChatClient(descriptor, "http://localhost", "", timeout, timeout,
                java.util.Map.of(), 4096, 1024);
        assertEquals(1024, capped.buildRequestBody(request).path("max_tokens").asInt());
        var extra = new OpenAiCompatChatClient(descriptor, "http://localhost", "", timeout, timeout,
                java.util.Map.of("max_tokens", 65_536), 4096, 16_384);
        assertEquals(2048, extra.buildRequestBody(request).path("max_tokens").asInt());
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 413, 422})
    void explicitContextOverflowIsClassifiedBeforeTruncatingDetail(int status) {
        for (String body : List.of(
                "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"bad request\"}}",
                "{\"error\":{\"type\":\"context_window_exceeded\"}}",
                "This model's maximum context length is 8192 tokens. However, you requested 9000 tokens.",
                "Prompt too long: 9000 tokens > 8192 maximum",
                "INPUT IS TOO LONG",
                "Request exceeds the input token limit of 8192 tokens",
                "Input token count exceeds 8192",
                "Input length exceeds the maximum allowed length",
                "Your input exceeds the context window of this model.",
                "Context window exceeded",
                "{\"error\":{\"message\":\"Prompt\\n  too long\"}}",
                "{\"error\":{\"message\":\"" + "x".repeat(350)
                        + "\",\"code\":\"context_length_exceeded\"}}")) {
            var failure = AbstractSseChatClient.classifyHttpStatus("test-model", status, body);
            assertEquals(ProviderFailure.Kind.CONTEXT_OVERFLOW, failure.kind(), body);
            assertTrue(failure.getMessage().contains("[test-model]"));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 413, 422})
    void ordinaryRequestAndOutputParameterErrorsAreNotContextOverflow(int status) {
        for (String body : List.of(
                "Bad request",
                "Request entity too large",
                "Payload exceeds the 32 MB limit",
                "{\"error\":{\"type\":\"request_too_large\",\"message\":\"image too large\"}}",
                "max_tokens must be greater than 0",
                "max_tokens is too large: 9000. This model supports at most 4096 completion tokens.",
                "max_tokens must be less than the maximum context length",
                "{\"error\":{\"param\":\"max_tokens\",\"message\":\"must be below maximum context length\"}}",
                "max_output_tokens must be at most 4096",
                "max_completion_tokens must be an integer",
                "{\"error\":{\"message\":\"invalid schema\"},\"input\":\"prompt too long\"}",
                "{\"error\":{\"code\":\"not_context_length_exceeded\",\"message\":\"bad request\"}}")) {
            assertFalse(ProviderFailure.isContextOverflow(body), body);
            assertEquals(ProviderFailure.Kind.REQUEST_INVALID,
                    AbstractSseChatClient.classifyHttpStatus("test", status, body).kind(), body);
        }
    }

    @Test
    void combinedInputAndOutputBudgetOverflowIsStillRecognized() {
        assertTrue(ProviderFailure.isContextOverflow("This model's maximum context length is 8192. "
                + "However, you requested 9000 tokens (8000 in the messages, 1000 in max_tokens)."));
        assertTrue(ProviderFailure.isContextOverflow("{\"error\":{\"param\":\"max_tokens\","
                + "\"code\":\"context_length_exceeded\"}}"));
    }

    @Test
    void emptyOrMissingDetailDoesNotImplyOverflow() {
        for (int status : new int[]{400, 413, 422}) {
            assertEquals(ProviderFailure.Kind.REQUEST_INVALID,
                    AbstractSseChatClient.classifyHttpStatus("test", status, null).kind());
            assertEquals(ProviderFailure.Kind.REQUEST_INVALID,
                    AbstractSseChatClient.classifyHttpStatus("test", status, "").kind());
        }
        assertFalse(ProviderFailure.isContextOverflow(null));
        assertFalse(ProviderFailure.isContextOverflow("   "));
    }

    @Test
    void otherHttpStatusesKeepTheirClassification() {
        String body = "context_length_exceeded";
        for (int status : new int[]{401, 403}) {
            assertEquals(ProviderFailure.Kind.AUTH_QUOTA,
                    AbstractSseChatClient.classifyHttpStatus("test", status, body).kind());
        }
        for (int status : new int[]{429, 500, 503}) {
            assertEquals(ProviderFailure.Kind.OVERLOAD,
                    AbstractSseChatClient.classifyHttpStatus("test", status, body).kind());
        }
        assertEquals(ProviderFailure.Kind.REQUEST_INVALID,
                AbstractSseChatClient.classifyHttpStatus("test", 404, body).kind());
    }
}
