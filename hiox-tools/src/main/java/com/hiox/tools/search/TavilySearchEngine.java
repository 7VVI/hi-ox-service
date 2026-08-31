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
 * Tavily 搜索实现（api key 环境变量 TAVILY_API_KEY）。
 * 失败一律返回空列表 + 告警日志：供应商故障不允许波及回合。
 */
@Capability(value = SearchEngineProvider.class, priority = 50)
public final class TavilySearchEngine implements SearchEngineProvider {

    private static final Logger log = LoggerFactory.getLogger(TavilySearchEngine.class);
    static final String API_KEY_ENV = "TAVILY_API_KEY";

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();

    @Override
    public String name() {
        return "tavily";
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
                ObjectNode body = Json.MAPPER.createObjectNode();
                body.put("query", query.text());
                body.put("max_results", Math.min(10, Math.max(1, query.topK())));
                body.put("search_depth", "basic");
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.tavily.com/search"))
                        .header("Authorization", "Bearer " + envKey())
                        .header("Content-Type", "application/json")
                        .timeout(budget)
                        .POST(HttpRequest.BodyPublishers.ofString(Json.toJson(body)))
                        .build();
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    log.warn("[tavily] http {}: {}", resp.statusCode(),
                            resp.body().substring(0, Math.min(200, resp.body().length())));
                    return List.<WebHit>of();
                }
                JsonNode results = Json.MAPPER.readTree(resp.body()).path("results");
                var hits = new ArrayList<WebHit>();
                for (JsonNode r : results) {
                    hits.add(new WebHit(r.path("title").asText(""), r.path("url").asText(""),
                            r.path("content").asText(""), "Tavily"));
                }
                return hits;
            } catch (Exception e) {
                log.warn("[tavily] search failed: {}", e.toString());
                return List.<WebHit>of();
            }
        });
    }
}
