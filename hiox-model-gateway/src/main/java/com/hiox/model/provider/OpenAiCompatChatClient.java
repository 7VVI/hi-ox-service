package com.hiox.model.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.ChatMessage;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.ToolDeclaration;
import com.hiox.model.chat.Usage;
import com.hiox.model.chat.sse.OpenAiStreamAggregator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenAI 兼容流式客户端。通义(qwen) / DeepSeek / Kimi / GLM / OpenAI 全部走这一个实现，
 * 差异只在 baseUrl + apiKey + model 名称。
 *
 * 超时模型：
 * - firstTokenTimeout：从发起到首个事件的最长时间（覆盖连接+排队+推理首包）；
 * - idleTimeout：相邻两个事件之间的最大静默时间（滚动重置）；
 * 两者到期都会 close 连接并回调 onError，错误分类供 FailoverChain 决策转移。
 */
public final class OpenAiCompatChatClient implements ChatModelClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatChatClient.class);

    private static final ScheduledExecutorService TIMEOUT_SCHEDULER =
            Executors.newScheduledThreadPool(1, r -> {
                var t = new Thread(r, "model-timeout-scheduler");
                t.setDaemon(true);
                return t;
            });

    private final ModelDescriptor descriptor;
    private final String baseUrl;
    private final String apiKey;
    private final HttpClient http;
    private final Duration firstTokenTimeout;
    private final Duration idleTimeout;
    /** 供应商侧思考/推理参数（reasoning_effort / thinking.effort 等），原样合入请求体。 */
    private final Map<String, Object> thinking;
    /** 思考 token 预算上限（thinking_budget）；仅当思考已启用（thinking 配置非空）时下发。 */
    private final int thinkingBudget;
    /** 模型级默认最长输出 tokens（「模型管理」配置）；null = 不限制。请求级 maxTokens 优先。 */
    private final Integer defaultMaxTokens;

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
        this.descriptor = descriptor;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey == null ? "" : apiKey;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.firstTokenTimeout = firstTokenTimeout;
        this.idleTimeout = idleTimeout;
        this.thinking = thinking == null ? Map.of() : thinking;
        this.thinkingBudget = thinkingBudget;
        this.defaultMaxTokens = defaultMaxTokens;
    }

    @Override
    public ModelDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public ChatCallHandle stream(ChatRequest request, Duration perCallFirstTokenTimeout, ChatStreamHandler handler) {
        Attempt attempt = new Attempt(handler);
        ObjectNode body = buildBody(request);
        logRequest(body);

        HttpRequest httpRequest;
        try {
            httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/chat/completions"))
                    .timeout(perCallFirstTokenTimeout)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(body),
                            StandardCharsets.UTF_8))
                    .build();
        } catch (Exception e) {
            attempt.fail(ProviderFailure.of(ProviderFailure.Kind.REQUEST_INVALID, descriptor.name(), e.getMessage()));
            return attempt;
        }

        CompletableFuture<HttpResponse<InputStream>> future =
                http.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofInputStream());

        future.whenComplete((resp, err) -> {
            if (err != null) {
                attempt.fail(ProviderFailure.of(ProviderFailure.Kind.CONNECT, descriptor.name(), rootMsg(err)));
                return;
            }
            int status = resp.statusCode();
            if (status < 200 || status >= 300) {
                String bodyText = readSmall(resp.body());
                attempt.fail(classifyHttpStatus(descriptor.name(), status, bodyText));
                return;
            }
            Thread.ofVirtual().name("model-pump-" + descriptor.name()).start(
                    () -> pump(resp.body(), attempt));
        });

        // 首包看门狗
        attempt.armFirstTokenWatchdog(firstTokenTimeout == null ? this.firstTokenTimeout : perCallFirstTokenTimeout);
        return attempt;
    }

    private void pump(InputStream in, Attempt attempt) {
        try (in) {
            var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            char[] buf = new char[2048];
            int n;
            while (!attempt.closed.get() && (n = reader.read(buf)) != -1) {
                for (ChatEvent ev : attempt.aggregator.feed(new String(buf, 0, n))) {
                    if (ev instanceof ChatEvent.Finish f) {
                        attempt.succeed(f.usage());
                        return;
                    }
                    attempt.out(ev);
                }
            }
            if (attempt.closed.get()) {
                return; // 外部已放弃（引擎看门狗/切换），静默退出
            }
            OpenAiStreamAggregator.End end = attempt.aggregator.endOfStream();
            for (ChatEvent ev : end.trailingEvents()) {
                if (ev instanceof ChatEvent.Finish f) {
                    attempt.succeed(f.usage());
                    return;
                }
                attempt.out(ev);
            }
            attempt.fail(ProviderFailure.of(ProviderFailure.Kind.PROTOCOL_VIOLATION, descriptor.name(),
                    "stream ended without finish_reason"));
        } catch (OpenAiStreamAggregator.StreamBodyErrorException e) {
            attempt.fail(ProviderFailure.of(ProviderFailure.Kind.REQUEST_INVALID, descriptor.name(), e.getMessage()));
        } catch (Exception e) {
            if (!attempt.closed.get()) {
                ProviderFailure.Kind kind = attempt.aggregator.sawAnyOutput()
                        ? ProviderFailure.Kind.IDLE_TIMEOUT
                        : ProviderFailure.Kind.CONNECT;
                attempt.fail(ProviderFailure.of(kind, descriptor.name(), rootMsg(e)));
            }
        }
    }

    private ProviderFailure classifyHttpStatus(String name, int status, String bodySnippet) {
        return switch (status) {
            case 401, 403 -> ProviderFailure.of(ProviderFailure.Kind.AUTH_QUOTA, name,
                    "auth rejected: " + snippet(bodySnippet));
            case 429 -> ProviderFailure.of(ProviderFailure.Kind.OVERLOAD, name,
                    "rate limited: " + snippet(bodySnippet));
            case 400, 404, 422 -> ProviderFailure.of(ProviderFailure.Kind.REQUEST_INVALID, name,
                    "bad request: " + snippet(bodySnippet));
            default -> ProviderFailure.of(ProviderFailure.Kind.OVERLOAD, name,
                    "http " + status + ": " + snippet(bodySnippet));
        };
    }

    private ObjectNode buildBody(ChatRequest req) {
        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("model", descriptor.name());
        body.put("stream", true);
        body.putObject("stream_options").put("include_usage", true);
        body.put("temperature", req.temperature() == null ? 0.3d : req.temperature());
        // 「模型管理」配置的模型级最长输出优先（max_tokens 只是上限，不影响实际停止）；
        // 未配置时用调用方请求值（主回合 2048 / 标题 128 等内置预算）
        if (defaultMaxTokens != null) {
            body.put("max_tokens", defaultMaxTokens.intValue());
        } else if (req.maxTokens() != null) {
            body.put("max_tokens", req.maxTokens());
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
        for (ChatMessage m : req.messages()) {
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
     * DEBUG 级别打印最终发往模型的完整请求体（消息序列 + 工具定义 + thinking 参数）。
     * 日志级别调到 DEBUG 自动开启；isDebugEnabled 守卫避免生产环境序列化大请求体的开销。
     * 打点在 OpenAiCompatChatClient 层——兜底链每次换供应商重试都会各自打印一次真实外发内容。
     */
    private void logRequest(ObjectNode body) {
        if (!log.isDebugEnabled()) {
            return;
        }
        log.debug("[llm-request] model={} url={} body={}",
                body.path("model").asText(""), baseUrl + "/chat/completions", body);
    }

    /**
     * 供应商侧思考/推理参数合入：yaml 里的 thinking 子树按原样并入请求体顶层。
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

    private ObjectNode toProtocolMessage(ChatMessage m) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        String role = m.role().name().toLowerCase();
        boolean visionContent = m.role() == ChatMessage.Role.USER && m.imageUrls() != null && !m.imageUrls().isEmpty();

        if (m.role() == ChatMessage.Role.TOOL) {
            node.put("role", role);
            node.put("tool_call_id", m.toolCallId());
            node.put("content", m.safeText());
            return node;
        }
        node.put("role", role);
        if (visionContent) {
            ArrayNode parts = node.putArray("content");
            parts.addObject().put("type", "text").put("text", m.safeText());
            for (String url : m.imageUrls()) {
                parts.addObject().put("type", "image_url")
                        .putObject("image_url").put("url", url);
            }
        } else if (m.role() == ChatMessage.Role.ASSISTANT
                && m.toolUses() != null && !m.toolUses().isEmpty()) {
            // 协议要求：带 tool_calls 的 assistant 消息 content 为 null（OpenAI/DeepSeek 均如此；
            // 空字符串会被部分供应商的消息校验直接拒绝）
            node.putNull("content");
        } else {
            node.put("content", m.safeText());
        }
        if (m.role() == ChatMessage.Role.ASSISTANT && m.toolUses() != null && !m.toolUses().isEmpty()) {
            ArrayNode calls = node.putArray("tool_calls");
            for (ChatMessage.ToolUse u : m.toolUses()) {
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

    private static String snippet(String s) {
        if (s == null) {
            return "";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    private static String readSmall(InputStream in) {
        try (in) {
            byte[] b = in.readNBytes(4096);
            return new String(b, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static String rootMsg(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getClass().getSimpleName() + (cur.getMessage() == null ? "" : ":" + cur.getMessage());
    }

    /**
     * 单次调用尝试：负责超时调度、终态一次性收敛、对外派发事件。
     */
    private final class Attempt implements ChatCallHandle {

        final AtomicBoolean closed = new AtomicBoolean(false);
        final OpenAiStreamAggregator aggregator = new OpenAiStreamAggregator();
        private final ChatStreamHandler delegate;
        private volatile ScheduledFuture<?> watchdogTask;
        private boolean terminalDelivered;

        Attempt(ChatStreamHandler delegate) {
            this.delegate = delegate;
        }

        void armFirstTokenWatchdog(Duration timeout) {
            scheduleTimeout(timeout, ProviderFailure.Kind.CONNECT, "first token timeout");
        }

        private void armIdleWatchdog() {
            scheduleTimeout(idleTimeout, ProviderFailure.Kind.IDLE_TIMEOUT, "idle stream timeout");
        }

        private synchronized void scheduleTimeout(Duration d, ProviderFailure.Kind kind, String what) {
            if (closed.get() || terminalDelivered) {
                return;
            }
            if (watchdogTask != null) {
                watchdogTask.cancel(false);
            }
            watchdogTask = TIMEOUT_SCHEDULER.schedule(() -> {
                if (closed.compareAndSet(false, true)) {
                    log.warn("[{}] {} after {}", descriptor.name(), what, d);
                    deliverTerminalError(ProviderFailure.of(kind, descriptor.name(), what));
                }
            }, d.toMillis(), TimeUnit.MILLISECONDS);
        }

        void out(ChatEvent event) {
            armIdleWatchdog(); // 每个事件重置静默计时
            try {
                delegate.onEvent(event);
            } catch (RuntimeException consumerBroken) {
                // 下游消费者异常不能拖垮供应商线程
                log.debug("[{}] handler dropped event", descriptor.name(), consumerBroken);
            }
        }

        synchronized void succeed(Usage usage) {
            if (terminalDelivered || closed.get()) {
                return;
            }
            terminalDelivered = true;
            disarm();
            try {
                delegate.onComplete(descriptor, usage);
            } catch (RuntimeException ignore) {
                // 上层收尾异常不回传（避免破坏 one-terminal 契约）
            }
        }

        synchronized void fail(Throwable t) {
            if (terminalDelivered || closed.get()) {
                return;
            }
            terminalDelivered = true;
            disarm();
            delegate.onError(t);
        }

        private void deliverTerminalError(Throwable t) {
            try {
                delegate.onError(t);
            } catch (RuntimeException ignore) {
                // 同上
            }
        }

        private void disarm() {
            if (watchdogTask != null) {
                watchdogTask.cancel(false);
                watchdogTask = null;
            }
        }

        @Override
        public synchronized void close() {
            closed.set(true);
            disarm();
        }
    }
}
