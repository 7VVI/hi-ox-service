package com.hiox.tools.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;
import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 智谱 Web Search 实现（api key 环境变量 ZHIPU_API_KEY，BigModel /paas/v4/web_search）。
 * 专长中文资讯检索：内置多个搜索源（search_std / search_pro / 搜狗 / 夸克），可限定发布时效。
 * <p>
 * 失败一律返回空列表 + 告警日志：供应商故障不允许波及回合，编排由 {@link WebSearchTool} 负责。
 * priority = 30 意味着排在 Tavily(50) 之前优先尝试——中文场景更对味；如需对调改注解即可。
 */
@Capability(value = SearchEngineProvider.class, priority = 30)
public final class ZhiPuWebSearchEngine implements SearchEngineProvider {

    private static final Logger log = LoggerFactory.getLogger(ZhiPuWebSearchEngine.class);

    static final String API_KEY_ENV = "ZHIPU_API_KEY";
    private static final URI ENDPOINT = URI.create("https://open.bigmodel.cn/api/paas/v4/web_search");

    /** 搜索侧可调项；默认值面向中文资讯检索，空项不随请求下发。 */
    public record Options(String searchEngine, boolean searchIntent, String recencyFilter) {
        public static Options defaults() {
            return new Options("search_std", false, null);
        }
    }

    private final HttpClient http;
    private final Options options;

    public ZhiPuWebSearchEngine() {
        this(Options.defaults());
    }

    public ZhiPuWebSearchEngine(Options options) {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build(), options);
    }

    ZhiPuWebSearchEngine(HttpClient http, Options options) {
        this.http = http;
        this.options = options;
    }

    @Override
    public String name() {
        return "zhipu-web-search";
    }

    @Override
    public boolean configured() {
        return envKey() != null && !envKey().isBlank();
    }

    private static String envKey() {
        return System.getenv(API_KEY_ENV);
    }

    @Override
    public CompletableFuture<List<WebHit>> search(WebQuery query, Duration budget) {
        if (!configured()) {
            return CompletableFuture.completedFuture(List.of());
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                return call(query, budget);
            } catch (Exception e) {
                log.warn("[zhipu-web-search] search failed: {}", e.toString());
                return List.<WebHit>of();
            }
        });
    }

    private List<WebHit> call(WebQuery query, Duration budget) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(ENDPOINT)
                .header("Authorization", "Bearer " + envKey())
                .header("Content-Type", "application/json")
                .timeout(budget)
                .POST(HttpRequest.BodyPublishers.ofString(Json.toJson(body(query))))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            log.warn("[zhipu-web-search] http {}: {}", resp.statusCode(), snippet(resp.body()));
            return List.of();
        }
        return parse(Json.MAPPER.readTree(resp.body()), query.topK());
    }

    /** 请求体：常量字段 + 可选项，只下发有意义的参数。 */
    private ObjectNode body(WebQuery query) {
        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("search_query", query.text());
        body.put("search_engine", options.searchEngine());
        body.put("search_intent", options.searchIntent());
        body.put("count", Math.min(10, Math.max(1, query.topK())));
        if (options.recencyFilter() != null && !options.recencyFilter().isBlank()) {
            body.put("search_recency_filter", options.recencyFilter());
        }
        return body;
    }

    /** 解析 search_result 数组 → 命中列表；字段缺失时给出可展示的降级值。 */
    static List<WebHit> parse(JsonNode root, int topK) {
        var hits = new ArrayList<WebHit>();
        for (JsonNode r : root.path("search_result")) {
            if (hits.size() >= topK) {
                break;
            }
            String media = r.path("media").asText("");
            hits.add(new WebHit(
                    r.path("title").asText(""),
                    r.path("link").asText(""),
                    describe(r),
                    media.isBlank() ? "智谱" : media));
        }
        return hits;
    }

    /** 摘要 = 正文 + [来源媒体] + 发布日期，模型引用时可交代出处。 */
    private static String describe(JsonNode r) {
        StringBuilder sb = new StringBuilder(r.path("content").asText(""));
        String media = r.path("media").asText("");
        String date = r.path("publish_date").asText("");
        if (!media.isBlank()) {
            sb.append(" [").append(media).append(']');
        }
        if (!date.isBlank()) {
            sb.append(' ').append(date);
        }
        return sb.toString();
    }

    private static String snippet(String s) {
        return s == null || s.isBlank() ? "(空响应)" : s.substring(0, Math.min(200, s.length()));
    }
}