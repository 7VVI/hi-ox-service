package com.hiox.model.chat.sse;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.common.Json;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.Usage;
import com.hiox.model.provider.ProviderFailure;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Anthropic Messages 协议（/v1/messages）SSE 增量聚合器。
 *
 * 事件形态：message_start → (content_block_start → content_block_delta* → content_block_stop)*
 * → message_delta(stop_reason, usage) → message_stop。
 * text_delta 透传为 ContentDelta；tool_use 块（content_block_start 带 id/name +
 * input_json_delta 分片）在 message_delta 的 stop_reason=tool_use 时统一物化为
 * ToolCallReady；thinking_delta 透传为 ReasoningDelta。
 */
public final class AnthropicStreamAggregator implements SseTranslator {

    private final StringBuilder lineBuffer = new StringBuilder();
    private final Map<Integer, BlockAcc> blocks = new LinkedHashMap<>();

    private String stopReason;
    private Usage usage;
    private boolean messageStopped;
    private boolean anyOutput;
    private boolean finishEmitted;

    @Override
    public List<ChatEvent> feed(String rawChunk) {
        List<ChatEvent> out = new ArrayList<>();
        if (rawChunk == null || rawChunk.isEmpty()) {
            return out;
        }
        lineBuffer.append(rawChunk);
        int nl;
        while ((nl = lineBuffer.indexOf("\n")) >= 0) {
            String line = lineBuffer.substring(0, nl);
            lineBuffer.delete(0, nl + 1);
            parseLine(line.trim(), out);
        }
        return out;
    }

    @Override
    public SseTranslator.End endOfStream() {
        List<ChatEvent> out = new ArrayList<>();
        maybeMaterializeFinish(out);
        return new SseTranslator.End(messageStopped, out, usage);
    }

    @Override
    public boolean sawAnyOutput() {
        return anyOutput;
    }

    @Override
    public ProviderFailure mapError(Exception e) {
        return e instanceof ProtocolErrorException pee
                ? ProviderFailure.of(ProviderFailure.Kind.REQUEST_INVALID, "stream", pee.getMessage())
                : null;
    }

    private void parseLine(String line, List<ChatEvent> out) {
        if (line.isEmpty() || line.startsWith(":")) {
            return;
        }
        if (!line.startsWith("data:")) {
            return; // event:/id:/ping 行按 data 帧内的 type 字段区分，无需单独处理
        }
        String payload = line.substring(5).trim();
        if (payload.isEmpty()) {
            return;
        }
        JsonNode root;
        try {
            root = Json.MAPPER.readTree(payload);
        } catch (Exception e) {
            return; // 单帧脏数据丢弃
        }
        String type = root.path("type").asText("");
        switch (type) {
            case "error" -> throw new ProtocolErrorException(
                    root.path("error").path("message").asText("stream error frame"));
            case "content_block_start" -> {
                JsonNode block = root.path("content_block");
                int index = root.path("index").asInt(0);
                String blockType = block.path("type").asText("");
                BlockAcc acc = blocks.computeIfAbsent(index, i -> new BlockAcc());
                acc.type = blockType;
                if ("tool_use".equals(blockType)) {
                    acc.id = block.path("id").asText();
                    acc.name = block.path("name").asText();
                }
            }
            case "content_block_delta" -> {
                int index = root.path("index").asInt(0);
                BlockAcc acc = blocks.computeIfAbsent(index, i -> new BlockAcc());
                JsonNode delta = root.path("delta");
                String deltaType = delta.path("type").asText("");
                switch (deltaType) {
                    case "text_delta" -> {
                        String text = delta.path("text").asText();
                        if (!text.isEmpty()) {
                            anyOutput = true;
                            out.add(new ChatEvent.ContentDelta(text));
                        }
                    }
                    case "thinking_delta" -> {
                        String text = delta.path("thinking").asText();
                        if (!text.isEmpty()) {
                            anyOutput = true;
                            out.add(new ChatEvent.ReasoningDelta(text));
                        }
                    }
                    case "input_json_delta" -> acc.args.append(delta.path("partial_json").asText());
                    default -> { /* 忽略未知 delta 形态 */ }
                }
            }
            case "message_delta" -> {
                JsonNode delta = root.path("delta");
                if (delta.hasNonNull("stop_reason")) {
                    stopReason = delta.path("stop_reason").asText();
                }
                JsonNode usageNode = root.path("usage");
                if (usageNode.isObject()) {
                    usage = new Usage(usageNode.path("input_tokens").asInt(0),
                            usageNode.path("output_tokens").asInt(0));
                }
            }
            case "message_stop" -> {
                messageStopped = true;
                maybeMaterializeFinish(out);
            }
            default -> { /* message_start / content_block_stop / ping 忽略 */ }
        }
    }

    private void maybeMaterializeFinish(List<ChatEvent> out) {
        if (finishEmitted || !messageStopped) {
            return;
        }
        finishEmitted = true;
        // tool_use 块物化为 ToolCallReady（按块序 = 输出序）
        int idx = 0;
        for (BlockAcc acc : blocks.values()) {
            if (!"tool_use".equals(acc.type) || acc.name == null || acc.name.isBlank()) {
                continue;
            }
            String args = acc.args.length() == 0 ? "{}" : acc.args.toString();
            out.add(new ChatEvent.ToolCallReady(idx++, acc.id, acc.name, args));
        }
        out.add(new ChatEvent.Finish(mapReason(stopReason), usage));
    }

    private FinishReason mapReason(String raw) {
        return switch (raw == null ? "" : raw) {
            case "end_turn", "stop_sequence" -> FinishReason.STOP;
            case "max_tokens" -> FinishReason.LENGTH;
            case "tool_use" -> FinishReason.TOOL_CALLS;
            case "refusal" -> FinishReason.CONTENT_FILTER;
            default -> FinishReason.ABNORMAL;
        };
    }

    static final class BlockAcc {
        String type;
        String id;
        String name;
        final StringBuilder args = new StringBuilder();
    }

    public static class ProtocolErrorException extends RuntimeException {
        public ProtocolErrorException(String message) {
            super(message);
        }
    }
}
