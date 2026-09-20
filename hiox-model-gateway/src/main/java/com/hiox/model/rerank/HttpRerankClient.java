package com.hiox.model.rerank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

/**
 * HTTP 重排客户端：Jina / Cohere / SiliconFlow 兼容 {@code POST {base}/rerank} 协议
 * （bge-reranker-v2-m3 等托管服务通用）。请求 {@code {model, query, documents, top_n,
 * return_documents:false}}，响应 {@code {results:[{index, relevance_score}]}}。
 *
 * <p>调用方（融合重排层）必须容错：本类抛 {@link IllegalStateException} 时按 RRF 排序降级。</p>
 */
public final class HttpRerankClient implements RerankClient {

    private final String baseUrl;
    private final String apiKey;
    private final String modelName;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public HttpRerankClient(String baseUrl, String apiKey, String modelName) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.modelName = modelName;
    }

    @Override
    public double[] rerank(String query, List<String> docs) {
        if (docs.isEmpty()) {
            return new double[0];
        }
        try {
            ObjectNode body = Json.MAPPER.createObjectNode();
            body.put("model", modelName);
            body.put("query", query);
            ArrayNode arr = body.putArray("documents");
            docs.forEach(arr::add);
            body.put("top_n", docs.size());
            body.put("return_documents", false);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/rerank"))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("rerank http " + resp.statusCode() + ": "
                        + resp.body().substring(0, Math.min(200, resp.body().length())));
            }
            return parseScores(resp.body(), docs.size());
        } catch (java.io.IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("rerank 调用失败: " + e.getMessage(), e);
        }
    }

    /** results[].index/relevance_score → 按文档位次对齐的分数数组（缺失位次计 0）。 */
    static double[] parseScores(String body, int size) {
        JsonNode results;
        try {
            results = Json.MAPPER.readTree(body).path("results");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("rerank 响应解析失败: " + e.getMessage(), e);
        }
        double[] out = new double[size];
        for (JsonNode r : results) {
            int idx = r.path("index").asInt(-1);
            if (idx >= 0 && idx < size) {
                out[idx] = r.path("relevance_score").asDouble(0);
            }
        }
        return out;
    }
}
