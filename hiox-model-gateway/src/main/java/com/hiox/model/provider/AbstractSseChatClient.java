package com.hiox.model.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.Usage;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.sse.SseTranslator;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * SSE 流式模型客户端模板（协议层封装的核心）：HTTP 发送、首包/空闲看门狗、
 * 终态一次性收敛、事件派发与协议无关；协议差异全部下沉到两个钩子——
 * {@link #buildRequestBody}（AgentMessage 列表 → 协议请求体）与
 * {@link #newTranslator}（协议 SSE → 统一 ChatEvent 状态机）。
 *
 * 超时模型：firstTokenTimeout 覆盖连接+排队+推理首包；idleTimeout 限制相邻
 * 事件间最大静默；到期 close 连接并回调 onError，错误分类供 FailoverChain 决策转移。
 */
public abstract class AbstractSseChatClient implements ChatModelClient {

    private static final Logger log = LoggerFactory.getLogger(AbstractSseChatClient.class);

    private static final ScheduledExecutorService TIMEOUT_SCHEDULER =
            Executors.newScheduledThreadPool(1, r -> {
                var t = new Thread(r, "model-timeout-scheduler");
                t.setDaemon(true);
                return t;
            });

    protected final ModelDescriptor descriptor;
    protected final String baseUrl;
    protected final String apiKey;
    private final HttpClient http;
    private final Duration firstTokenTimeout;
    private final Duration idleTimeout;
    /** 供应商侧思考/推理参数（按协议形状合入请求体）。 */
    protected final Map<String, Object> thinking;
    /** 思考 token 预算上限（仅思考启用时下发）。 */
    protected final int thinkingBudget;
    /** 模型级默认最长输出 tokens（「模型管理」配置）；null = 不限制。 */
    protected final Integer defaultMaxTokens;

    protected AbstractSseChatClient(ModelDescriptor descriptor, String baseUrl, String apiKey,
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

    /** 协议端点完整 URL（如 .../chat/completions、.../v1/messages、.../responses）。 */
    protected abstract String endpointUrl();

    /** AgentMessage 列表 + 工具声明 + thinking → 协议请求体。 */
    protected abstract ObjectNode buildRequestBody(ChatRequest request);

    /** 协议 SSE 翻译器（每次调用新建，内部状态机不可复用）。 */
    protected abstract SseTranslator newTranslator();

    /** 协议鉴权/版本头（默认 Bearer；Anthropic 覆盖为 x-api-key + anthropic-version）。 */
    protected void applyProtocolHeaders(HttpRequest.Builder builder) {
        builder.header("Authorization", "Bearer " + apiKey);
    }

    /** 协议请求体的 DEBUG 打印钩子（子类补充端点信息）。 */
    protected void logRequest(ObjectNode body) {
        if (log.isDebugEnabled()) {
            log.debug("[llm-request] model={} url={} body={}", descriptor.name(), endpointUrl(), body);
        }
    }

    @Override
    public final ChatCallHandle stream(ChatRequest request, Duration perCallFirstTokenTimeout, ChatStreamHandler handler) {
        Attempt attempt = new Attempt(handler);
        HttpRequest httpRequest;
        try {
            ObjectNode body = buildRequestBody(request);
            logRequest(body);
            var builder = HttpRequest.newBuilder()
                    .uri(URI.create(endpointUrl()))
                    .timeout(perCallFirstTokenTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream");
            applyProtocolHeaders(builder);
            httpRequest = builder.POST(HttpRequest.BodyPublishers.ofString(
                    Json.MAPPER.writeValueAsString(body), StandardCharsets.UTF_8)).build();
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
                attempt.fail(classifyHttpStatus(descriptor.name(), status, readSmall(resp.body())));
                return;
            }
            Thread.ofVirtual().name("model-pump-" + descriptor.name()).start(() -> pump(resp.body(), attempt));
        });

        attempt.armFirstTokenWatchdog(firstTokenTimeout == null ? this.firstTokenTimeout : perCallFirstTokenTimeout);
        return attempt;
    }

    private void pump(InputStream in, Attempt attempt) {
        SseTranslator translator = newTranslator();
        try (in) {
            var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            char[] buf = new char[2048];
            int n;
            while (!attempt.closed.get() && (n = reader.read(buf)) != -1) {
                for (ChatEvent ev : translator.feed(new String(buf, 0, n))) {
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
            SseTranslator.End end = translator.endOfStream();
            for (ChatEvent ev : end.trailingEvents()) {
                if (ev instanceof ChatEvent.Finish f) {
                    attempt.succeed(f.usage());
                    return;
                }
                attempt.out(ev);
            }
            attempt.fail(ProviderFailure.of(ProviderFailure.Kind.PROTOCOL_VIOLATION, descriptor.name(),
                    "stream ended without finish frame"));
        } catch (Exception e) {
            if (attempt.closed.get()) {
                return;
            }
            ProviderFailure mapped = translator.mapError(e);
            if (mapped != null) {
                attempt.fail(mapped);
                return;
            }
            ProviderFailure.Kind kind = translator.sawAnyOutput()
                    ? ProviderFailure.Kind.IDLE_TIMEOUT
                    : ProviderFailure.Kind.CONNECT;
            attempt.fail(ProviderFailure.of(kind, descriptor.name(), rootMsg(e)));
        }
    }

    protected static ProviderFailure classifyHttpStatus(String name, int status, String bodySnippet) {
        if ((status == 400 || status == 413 || status == 422) && ProviderFailure.isContextOverflow(bodySnippet)) {
            return ProviderFailure.of(ProviderFailure.Kind.CONTEXT_OVERFLOW, name,
                    "context overflow: " + snippet(bodySnippet));
        }
        return switch (status) {
            case 401, 403 -> ProviderFailure.of(ProviderFailure.Kind.AUTH_QUOTA, name,
                    "auth rejected: " + snippet(bodySnippet));
            case 429 -> ProviderFailure.of(ProviderFailure.Kind.OVERLOAD, name,
                    "rate limited: " + snippet(bodySnippet));
            case 400, 404, 413, 422 -> ProviderFailure.of(ProviderFailure.Kind.REQUEST_INVALID, name,
                    "bad request: " + snippet(bodySnippet));
            default -> ProviderFailure.of(ProviderFailure.Kind.OVERLOAD, name,
                    "http " + status + ": " + snippet(bodySnippet));
        };
    }

    /** 模型配置只能收紧调用方的输出预留，不能扩大已完成上下文预算的请求。 */
    protected Integer effectiveMaxTokens(ChatRequest request) {
        if (request.maxTokens() == null) return defaultMaxTokens;
        return defaultMaxTokens == null ? request.maxTokens() : Math.min(defaultMaxTokens, request.maxTokens());
    }

    protected static String snippet(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("\\s+", " ").trim().length() <= 300
                ? s.replaceAll("\\s+", " ").trim()
                : s.replaceAll("\\s+", " ").trim().substring(0, 300);
    }

    protected static String readSmall(InputStream in) {
        try (in) {
            byte[] b = in.readNBytes(4096);
            return new String(b, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    protected static String rootMsg(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getClass().getSimpleName() + (cur.getMessage() == null ? "" : ":" + cur.getMessage());
    }

    /** 系统注入类自定义消息（SYSTEM/SUMMARY/BRANCH_INFO）合并后的文本。 */
    protected static String joinSystemText(List<AgentMessage> messages) {
        var sb = new StringBuilder();
        for (AgentMessage m : messages) {
            if (m.role() == AgentMessage.Role.SYSTEM || m.isCustom()) {
                if (!sb.isEmpty()) {
                    sb.append("\n\n");
                }
                sb.append(m.safeText());
            }
        }
        return sb.toString();
    }

    /**
     * 单次调用尝试：负责超时调度、终态一次性收敛、对外派发事件。
     */
    private final class Attempt implements ChatCallHandle {

        final AtomicBoolean closed = new AtomicBoolean(false);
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
                if (closed.get() || terminalDelivered) {
                    return;
                }
                fail(ProviderFailure.of(kind, descriptor.name(), what));
            }, d.toMillis(), TimeUnit.MILLISECONDS);
        }

        void out(ChatEvent ev) {
            if (terminalDelivered || closed.get()) {
                return;
            }
            armIdleWatchdog(); // 有事件流动即滚动重置空闲看门狗
            delegate.onEvent(ev);
        }

        void succeed(Usage usage) {
            if (terminalDelivered || closed.get()) {
                return;
            }
            terminalDelivered = true;
            if (watchdogTask != null) {
                watchdogTask.cancel(false);
            }
            delegate.onComplete(descriptor, usage);
        }

        void fail(ProviderFailure failure) {
            if (terminalDelivered || closed.get()) {
                return;
            }
            terminalDelivered = true;
            if (watchdogTask != null) {
                watchdogTask.cancel(false);
            }
            delegate.onError(failure);
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }
}
