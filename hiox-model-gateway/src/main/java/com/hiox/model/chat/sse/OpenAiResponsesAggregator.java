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
 * OpenAI Responses 协议（/responses）SSE 增量聚合器。
 *
 * 关心的事件：response.output_text.delta（正文增量）、
 * response.output_item.added(type=function_call，取 call_id/name)、
 * response.function_call_arguments.delta（参数分片）、
 * response.completed（usage + 终止判定）。
 * 工具调用在 completed 时统一物化为 ToolCallReady（参数已聚合完整）。
 */
public final class OpenAiResponsesAggregator implements SseTranslator {

    private final StringBuilder lineBuffer = new StringBuilder();
    private final Map<Integer, CallAcc> callsByIndex = new LinkedHashMap<>();

    private Usage usage;
    private boolean completedSeen;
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
        if (!finishEmitted) {
            maybeMaterializeFinish(out, completedSeen ? "completed" : "aborted", null);
        }
        return new SseTranslator.End(completedSeen, out, usage);
    }

    @Override
    public boolean sawAnyOutput() {
        return anyOutput;
    }

    @Override
    public ProviderFailure mapError(Exception e) {
        return e instanceof ProtocolErrorException pee
                ? ProviderFailure.requestError("stream", pee.getMessage())
                : null;
    }

    private void parseLine(String line, List<ChatEvent> out) {
        if (line.isEmpty() || !line.startsWith("data:")) {
            return;
        }
        String payload = line.substring(5).trim();
        if (payload.isEmpty() || "[DONE]".equals(payload)) {
            return;
        }
        JsonNode root;
        try {
            root = Json.MAPPER.readTree(payload);
        } catch (Exception e) {
            return;
        }
        String type = root.path("type").asText("");
        switch (type) {
            case "error" -> throw new ProtocolErrorException(
                    (root.hasNonNull("error") ? root.path("error") : root).toString());
            case "response.failed" -> {
                JsonNode error = root.path("response").path("error");
                if (error.isMissingNode() || error.isNull()) {
                    error = root.path("error");
                }
                throw new ProtocolErrorException(error.toString());
            }
            case "response.output_text.delta" -> {
                String delta = root.path("delta").asText();
                if (!delta.isEmpty()) {
                    anyOutput = true;
                    out.add(new ChatEvent.ContentDelta(delta));
                }
            }
            case "response.reasoning_summary_text.delta" -> {
                String delta = root.path("delta").asText();
                if (!delta.isEmpty()) {
                    anyOutput = true;
                    out.add(new ChatEvent.ReasoningDelta(delta));
                }
            }
            case "response.output_item.added" -> {
                JsonNode item = root.path("item");
                if ("function_call".equals(item.path("type").asText())) {
                    int idx = root.path("output_index").asInt(callsByIndex.size());
                    CallAcc acc = callsByIndex.computeIfAbsent(idx, i -> new CallAcc());
                    acc.callId = item.path("call_id").asText(item.path("id").asText());
                    acc.name = item.path("name").asText();
                }
            }
            case "response.function_call_arguments.delta" -> {
                int idx = root.path("output_index").asInt(0);
                CallAcc acc = callsByIndex.computeIfAbsent(idx, i -> new CallAcc());
                acc.args.append(root.path("delta").asText());
            }
            case "response.completed", "response.incomplete" -> {
                JsonNode resp = root.path("response");
                JsonNode usageNode = resp.path("usage");
                if (usageNode.isObject()) {
                    usage = new Usage(usageNode.path("input_tokens").asInt(0),
                            usageNode.path("output_tokens").asInt(0));
                }
                // completed 的 output 数组里有完整的 function_call（兜底补齐未经过 added 事件的成员）
                for (JsonNode item : resp.path("output")) {
                    if ("function_call".equals(item.path("type").asText())) {
                        String callId = item.path("call_id").asText(item.path("id").asText());
                        registerIfAbsent(callId, item.path("name").asText(),
                                item.path("arguments").asText("{}"));
                    }
                }
                completedSeen = true;
                maybeMaterializeFinish(out, resp.path("status").asText("completed"),
                        resp.path("incomplete_details").path("reason").asText(null));
            }
            default -> { /* created / in_progress / 其它噪声忽略 */ }
        }
    }

    private void registerIfAbsent(String callId, String name, String argsJson) {
        for (CallAcc acc : callsByIndex.values()) {
            if (callId.equals(acc.callId)) {
                return; // 已通过事件流注册
            }
        }
        CallAcc acc = callsByIndex.computeIfAbsent(callsByIndex.size(), i -> new CallAcc());
        acc.callId = callId;
        acc.name = name;
        if (acc.args.length() == 0 && argsJson != null && !argsJson.isBlank()) {
            acc.args.append(argsJson);
        }
    }

    private void maybeMaterializeFinish(List<ChatEvent> out, String status, String incompleteReason) {
        if (finishEmitted) {
            return;
        }
        finishEmitted = true;
        int idx = 0;
        for (CallAcc acc : callsByIndex.values()) {
            if (acc.name == null || acc.name.isBlank()) {
                continue;
            }
            String args = acc.args.length() == 0 ? "{}" : acc.args.toString();
            out.add(new ChatEvent.ToolCallReady(idx++, acc.callId, acc.name, args));
        }
        FinishReason reason;
        if (incompleteReason != null && "max_output_tokens".equals(incompleteReason)) {
            reason = FinishReason.LENGTH;
        } else if (!callsByIndex.isEmpty()) {
            reason = FinishReason.TOOL_CALLS;
        } else if ("completed".equals(status)) {
            reason = FinishReason.STOP;
        } else {
            reason = FinishReason.ABNORMAL;
        }
        out.add(new ChatEvent.Finish(reason, usage));
    }

    static final class CallAcc {
        String callId;
        String name;
        final StringBuilder args = new StringBuilder();
    }

    public static class ProtocolErrorException extends RuntimeException {
        public ProtocolErrorException(String message) {
            super(message);
        }
    }
}
