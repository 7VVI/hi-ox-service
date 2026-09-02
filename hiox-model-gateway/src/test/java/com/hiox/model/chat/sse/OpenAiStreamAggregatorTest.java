package com.hiox.model.chat.sse;

import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.FinishReason;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiStreamAggregatorTest {

    private static String frame(String json) {
        return "data: " + json + "\n\n";
    }

    @Test
    void contentDeltasAcrossChunkBoundaries() {
        var agg = new OpenAiStreamAggregator();
        // 一个 SSE 帧被网络切在中间
        String full = frame("{\"choices\":[{\"delta\":{\"content\":\"你好测绘\"}}]}");
        List<ChatEvent> all = new ArrayList<>();
        all.addAll(agg.feed(full.substring(0, 20)));
        all.addAll(agg.feed(full.substring(20)));
        assertEquals(1, all.size());
        assertTrue(all.get(0) instanceof ChatEvent.ContentDelta);
        assertEquals("你好测绘", ((ChatEvent.ContentDelta) all.get(0)).text());
    }

    @Test
    void toolCallFragmentsMergedAndMaterializedAtFinish() {
        var agg = new OpenAiStreamAggregator();
        List<ChatEvent> all = new ArrayList<>();
        all.addAll(agg.feed(frame(
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\","
                        + "\"function\":{\"name\":\"product_catalog\",\"arguments\":\"\"}}]}}]}")));
        all.addAll(agg.feed(frame(
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                        + "\"function\":{\"arguments\":\"{\\\"sku\\\":\\\"HT-200\"}}]}}]}")));
        all.addAll(agg.feed(frame(
                "{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}")));
        all.addAll(agg.feed(frame("[DONE]")));

        long toolReady = all.stream().filter(e -> e instanceof ChatEvent.ToolCallReady).count();
        assertEquals(1, toolReady);
        var ready = (ChatEvent.ToolCallReady) all.stream()
                .filter(e -> e instanceof ChatEvent.ToolCallReady).findFirst().orElseThrow();
        assertEquals("c1", ready.id());
        assertEquals("product_catalog", ready.name());
        assertEquals("{\"sku\":\"HT-200", ready.argsJson());

        var finish = (ChatEvent.Finish) all.get(all.size() - 1);
        assertEquals(FinishReason.TOOL_CALLS, finish.reason());
    }

    @Test
    void missingDoneButFinishReasonPresent_isCleanWithSyntheticFinish() {
        var agg = new OpenAiStreamAggregator();
        List<ChatEvent> events = new ArrayList<>(agg.feed(frame(
                "{\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}")));
        assertEquals(1, events.size()); // 只有 delta，Finish 还没发

        var end = agg.endOfStream();
        assertTrue(end.clean());
        assertEquals(1, end.trailingEvents().size());
        assertEquals(FinishReason.STOP, ((ChatEvent.Finish) end.trailingEvents().get(0)).reason());
    }

    @Test
    void abnormalEofWithoutFinish_isUnclean() {
        var agg = new OpenAiStreamAggregator();
        List<ChatEvent> events = new ArrayList<>(agg.feed(frame(
                "{\"choices\":[{\"delta\":{\"content\":\"部分输出\"}}]}")));
        assertEquals(1, events.size());
        assertFalse(agg.sawAnyOutput() == false);
        var end = agg.endOfStream();
        assertFalse(end.clean(), "无 finish_reason 的 EOF 应判定为流截断");
    }

    @Test
    void usageFrameCapturedAndReasoningAdapted() {
        var agg = new OpenAiStreamAggregator();
        List<ChatEvent> all = new ArrayList<>();
        all.addAll(agg.feed(frame(
                "{\"choices\":[{\"delta\":{\"reasoning_content\":\"思考中…\"}}]}")));
        all.addAll(agg.feed(frame(
                "{\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":7},"
                        + "\"choices\":[],\"finish_reason\":null}")));
        all.addAll(agg.feed(frame(
                "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")));
        all.addAll(agg.feed(frame("[DONE]")));

        assertTrue(all.get(0) instanceof ChatEvent.ReasoningDelta);
        var finish = (ChatEvent.Finish) all.get(all.size() - 1);
        assertEquals(100, finish.usage().promptTokens());
        assertEquals(7, finish.usage().completionTokens());
    }

    @Test
    void dirtyFrameIsSkippedWithoutKillingStream() {
        var agg = new OpenAiStreamAggregator();
        List<ChatEvent> all = new ArrayList<>();
        all.addAll(agg.feed("data: {not-json\n\n"));
        all.addAll(agg.feed(frame("{\"choices\":[{\"delta\":{\"content\":\"正常\"}}]}")));
        assertEquals(1, all.size());
        assertEquals("正常", ((ChatEvent.ContentDelta) all.get(0)).text());
    }
}
