package com.hiox.model.chat.sse;

import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.provider.ProviderFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamErrorClassificationTest {

    record Protocol(String name, Supplier<SseTranslator> translator, Function<String, String> envelope) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Protocol> protocols() {
        return Stream.of(
                new Protocol("OpenAI chat", OpenAiStreamAggregator::new, error -> "{\"error\":" + error + "}"),
                new Protocol("Anthropic", AnthropicStreamAggregator::new,
                        error -> "{\"type\":\"error\",\"error\":" + error + "}"),
                new Protocol("Responses top-level", OpenAiResponsesAggregator::new,
                        error -> "{\"type\":\"error\"," + error.substring(1)),
                new Protocol("Responses nested", OpenAiResponsesAggregator::new,
                        error -> "{\"type\":\"error\",\"error\":" + error + "}"),
                new Protocol("Responses failed", OpenAiResponsesAggregator::new,
                        error -> "{\"type\":\"response.failed\",\"response\":{\"status\":\"failed\",\"error\":"
                                + error + "}}"));
    }

    @ParameterizedTest(name = "{0}: context overflow")
    @MethodSource("protocols")
    void explicitContextErrorsArePreservedAcrossProtocolAndChunkBoundaries(Protocol protocol) {
        for (String error : List.of(
                "{\"code\":\"context_length_exceeded\"}",
                "{\"code\":\"CONTEXT_WINDOW_EXCEEDED\",\"message\":\"bad request\"}",
                "{\"message\":\"This model's maximum context length is 8192 tokens\"}",
                "{\"message\":\"Prompt too long: 9000 > 8192\"}",
                "{\"message\":\"Request exceeds the input token limit\"}")) {
            var failure = mapFrame(protocol, error);
            assertEquals(ProviderFailure.Kind.CONTEXT_OVERFLOW, failure.kind(), error);
        }
    }

    @ParameterizedTest(name = "{0}: invalid request")
    @MethodSource("protocols")
    void ordinaryBadRequestAndMaxTokensErrorsAreNotOverflow(Protocol protocol) {
        for (String error : List.of(
                "{\"message\":\"bad request\"}",
                "{\"message\":\"max_tokens must be greater than zero\"}",
                "{\"message\":\"max_tokens must be below the maximum context length\"}",
                "{\"message\":\"max_output_tokens exceeds the output limit\"}",
                "{\"code\":\"request_too_large\",\"message\":\"image payload exceeds 32MB\"}")) {
            assertEquals(ProviderFailure.Kind.REQUEST_INVALID, mapFrame(protocol, error).kind(), error);
        }
        assertNull(protocol.translator.get().mapError(new IllegalStateException("context_length_exceeded")),
                "非协议错误不能仅因异常消息包含关键词被重分类");
    }

    @Test
    void anthropicErrorTypeAloneIdentifiesOverflow() {
        var agg = new AnthropicStreamAggregator();
        var error = assertThrows(AnthropicStreamAggregator.ProtocolErrorException.class,
                () -> agg.feed("data: {\"type\":\"error\",\"error\":{\"type\":\"context_window_exceeded\"}}\n\n"));
        assertEquals(ProviderFailure.Kind.CONTEXT_OVERFLOW, agg.mapError(error).kind());
    }

    @Test
    void normalOutputLengthLimitsRemainFinishEvents() {
        var openAi = new OpenAiStreamAggregator();
        openAi.feed("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}\n\n");
        assertLengthFinish(openAi.feed("data: [DONE]\n\n"));

        var anthropic = new AnthropicStreamAggregator();
        anthropic.feed("data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"}}\n\n");
        assertLengthFinish(anthropic.feed("data: {\"type\":\"message_stop\"}\n\n"));

        var responses = new OpenAiResponsesAggregator();
        assertLengthFinish(responses.feed("data: {\"type\":\"response.incomplete\",\"response\":{"
                + "\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}\n\n"));
    }

    private static ProviderFailure mapFrame(Protocol protocol, String error) {
        var agg = protocol.translator.get();
        String frame = "data: " + protocol.envelope.apply(error) + "\n\n";
        int split = frame.length() / 2;
        assertTrue(agg.feed(frame.substring(0, split)).isEmpty());
        var exception = assertThrows(RuntimeException.class, () -> agg.feed(frame.substring(split)));
        var failure = agg.mapError(exception);
        assertNotNull(failure);
        assertTrue(failure.getMessage().contains(error.substring(1, error.length() - 1)),
                "保留原始 code/message，不能被 response.status 覆盖");
        return failure;
    }

    private static void assertLengthFinish(List<ChatEvent> events) {
        assertEquals(1, events.size());
        assertEquals(FinishReason.LENGTH, ((ChatEvent.Finish) events.get(0)).reason());
    }
}
