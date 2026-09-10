package com.hiox.model.chat.sse;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.common.Json;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.Usage;
import com.hiox.model.provider.ProviderFailure;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * OpenAI 兼容 SSE 增量聚合器（通义/DeepSeek/Kimi/GLM/OpenAI 通用）。
 *
 * 职责：
 * 1. 处理跨 TCP chunk 的半行缓冲（SSE 行边界与网络包边界无关）；
 * 2. content / reasoning_content 直接透传为增量事件（DeepSeek 思维链适配）；
 * 3. tool_calls 分片按 index 合并（首帧 name/id，后续帧增量 arguments），
 *    在 finish_reason 出现时一次性物化为 ToolCallReady；
 * 4. usage 抓取；[DONE] 或 EOF 时给出终止判定。
 *
 * 该类是纯函数式状态机：不做任何 IO，方便单测穷举网络切分场景。
 */
public final class OpenAiStreamAggregator implements SseTranslator {

    private final StringBuilder lineBuffer = new StringBuilder();
    private final Map<Integer, ToolAcc> toolAccs = new LinkedHashMap<>();
    private final List<ChatEvent.ToolCallReady> emittedToolCalls = new ArrayList<>();

    private String finishReasonRaw;
    private Usage usage;
    private boolean doneSeen;
    private boolean anyOutput;
    private boolean finishEmitted;

    /** 喂入一段原始字节解码后的文本，返回此段新产生的完整事件。 */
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

    /**
     * 流结束。缺 [DONE] 但已捕获 finish_reason 的厂商行为视为正常收尾并补发 Finish。
     *
     * @return End(clean=协议是否完整)。clean=false 表示流被异常截断。
     */
    @Override
    public SseTranslator.End endOfStream() {
        List<ChatEvent> out = new ArrayList<>();
        Optional<ChatEvent.Finish> finish = maybeMaterializeFinish(out);
        boolean clean = finish.isPresent();
        return new SseTranslator.End(clean, out, usage);
    }

    @Override
    public boolean sawAnyOutput() {
        return anyOutput;
    }

    private void parseLine(String line, List<ChatEvent> out) {
        if (line.isEmpty() || line.startsWith(":") || line.startsWith("event:") || line.startsWith("id:")) {
            return; // 注释/保活或非 data 行
        }
        if (!line.startsWith("data:")) {
            return; // 容忍个别厂商直接吐 JSON 帧的情况不存在时不处理
        }
        String payload = line.substring(5).trim();
        if (payload.isEmpty()) {
            return;
        }
        if ("[DONE]".equals(payload)) {
            doneSeen = true;
            maybeMaterializeFinish(out);
            return;
        }
        JsonNode root;
        try {
            root = Json.MAPPER.readTree(payload);
        } catch (Exception e) {
            return; // 单帧脏数据丢弃，不影响整体流（无崩溃原则在协议层的体现）
        }
        if (root.hasNonNull("error")) {
            // 部分厂商把错误作为 200 流内 JSON 下发
            throw new StreamBodyErrorException(root.path("error").path("message").asText("stream error frame"));
        }
        JsonNode usageNode = root.path("usage");
        if (usageNode.isObject() && (usageNode.hasNonNull("prompt_tokens") || usageNode.hasNonNull("total_tokens"))) {
            usage = new Usage(usageNode.path("prompt_tokens").asInt(0), usageNode.path("completion_tokens").asInt(0));
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return; // 纯 usage 帧
        }
        JsonNode choice = choices.get(0);
        JsonNode delta = choice.path("delta");

        String reasoning = delta.path("reasoning_content").asText(null);
        if (reasoning != null && !reasoning.isEmpty()) {
            anyOutput = true;
            out.add(new ChatEvent.ReasoningDelta(reasoning));
        }
        JsonNode contentNode = delta.path("content");
        // 工具调用帧的 content 通常为 null，只有文本帧才有意义
        if (contentNode.isTextual()) {
            String content = contentNode.asText();
            if (!content.isEmpty()) {
                anyOutput = true;
                out.add(new ChatEvent.ContentDelta(content));
            }
        }
        JsonNode toolCalls = delta.path("tool_calls");
        if (toolCalls.isArray()) {
            for (JsonNode tc : toolCalls) {
                int idx = tc.path("index").asInt(0);
                ToolAcc acc = toolAccs.computeIfAbsent(idx, i -> new ToolAcc());
                if (tc.hasNonNull("id")) {
                    acc.id = tc.get("id").asText();
                }
                JsonNode fn = tc.path("function");
                if (fn.hasNonNull("name")) {
                    // 有些厂商把完整名字一次给全；有些分片累加
                    String piece = fn.get("name").asText();
                    acc.name = (acc.name == null ? "" : acc.name) + piece;
                }
                if (fn.hasNonNull("arguments")) {
                    acc.args.append(fn.get("arguments").asText());
                }
            }
        }
        JsonNode fr = choice.path("finish_reason");
        if (fr.isTextual() && !"null".equals(fr.asText())) {
            finishReasonRaw = fr.asText(); // 到终点了，Finish 在 DONE/EOF 统一物化
        }
    }

    private Optional<ChatEvent.Finish> maybeMaterializeFinish(List<ChatEvent> out) {
        if (finishEmitted || (!doneSeen && finishReasonRaw == null)) {
            return Optional.empty();
        }
        finishEmitted = true;
        materializeToolCalls(out);
        ChatEvent.Finish f = new ChatEvent.Finish(mapReason(finishReasonRaw), usage);
        out.add(f);
        return Optional.of(f);
    }

    private void materializeToolCalls(List<ChatEvent> out) {
        toolAccs.entrySet().stream()
                .sorted(Comparator.comparingInt(Map.Entry::getKey))
                .forEach(e -> {
                    var acc = e.getValue();
                    if (acc.name == null || acc.name.isBlank()) {
                        return; // 协议不完整的工具调用直接丢弃
                    }
                    String args = acc.args.length() == 0 ? "{}" : acc.args.toString();
                    var ev = new ChatEvent.ToolCallReady(e.getKey(), acc.id, acc.name, args);
                    emittedToolCalls.add(ev);
                    out.add(ev);
                });
        toolAccs.clear();
    }

    private FinishReason mapReason(String raw) {
        if (raw == null) {
            return doneSeen ? FinishReason.STOP : FinishReason.ABNORMAL;
        }
        return switch (raw) {
            case "stop" -> FinishReason.STOP;
            case "length", "max_tokens" -> FinishReason.LENGTH;
            case "tool_calls", "function_call" -> FinishReason.TOOL_CALLS;
            case "content_filter" -> FinishReason.CONTENT_FILTER;
            default -> FinishReason.ABNORMAL;
        };
    }

    static final class ToolAcc {
        String id;
        String name;
        final StringBuilder args = new StringBuilder();
    }

    @Override
    public ProviderFailure mapError(Exception e) {
        return e instanceof StreamBodyErrorException sbe
                ? ProviderFailure.of(ProviderFailure.Kind.REQUEST_INVALID, "stream", sbe.getMessage())
                : null;
    }

    public static class StreamBodyErrorException extends RuntimeException {
        public StreamBodyErrorException(String message) {
            super(message);
        }
    }
}
