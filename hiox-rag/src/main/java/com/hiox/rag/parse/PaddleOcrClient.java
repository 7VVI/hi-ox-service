package com.hiox.rag.parse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;

/**
 * PaddleOCR 服务接入（HTTP 形态，服务端独立部署）。
 * 协议采用常见 PaddleOCR serving 布局：POST {url} body={"images":["<base64>"]}
 * resp={"results":[[{"text":"..","confidence":..}]]}
 *
 * 若你的部署是 PP-Structure / PaddleX 版本，仅需改 parseResp 适配字段。
 */
public final class PaddleOcrClient implements OcrClient {

    private static final Logger log = LoggerFactory.getLogger(PaddleOcrClient.class);

    public static final String URL_ENV = "PADDLE_OCR_URL";

    private final String url;                       // 为空即未配置
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public PaddleOcrClient(String urlFromConfig) {
        this.url = urlFromConfig == null || urlFromConfig.isBlank()
                ? System.getenv(URL_ENV) : urlFromConfig;
    }

    @Override
    public boolean configured() {
        return url != null && !url.isBlank();
    }

    @Override
    public String recognize(byte[] image) {
        if (!configured() || image == null || image.length == 0) {
            return "";
        }
        try {
            ObjectNode body = Json.MAPPER.createObjectNode();
            ArrayNode imgs = body.putArray("images");
            imgs.add(Base64.getEncoder().encodeToString(image));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.toJson(body)))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                log.warn("[ocr] http {}: {}", resp.statusCode(),
                        resp.body().substring(0, Math.min(160, resp.body().length())));
                return "";
            }
            return parseResp(resp.body());
        } catch (Exception e) {
            log.warn("[ocr] recognize failed: {}", e.toString());
            return "";
        }
    }

    static String parseResp(String json) {
        try {
            JsonNode root = Json.MAPPER.readTree(json);
            JsonNode first = root.path("results").path(0);
            var sb = new StringBuilder();
            for (JsonNode line : first) {
                String t = line.path("text").asText("");
                if (!t.isBlank()) sb.append(t).append('\n');
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "";
        }
    }
}
