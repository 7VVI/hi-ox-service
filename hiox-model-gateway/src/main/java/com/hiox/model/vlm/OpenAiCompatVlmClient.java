package com.hiox.model.vlm;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.common.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** OpenAI 兼容视觉模型实现（qwen-vl / glm-4v / gpt-4o-mini 等通用）。 */
public final class OpenAiCompatVlmClient implements VlmClient {

    private final String baseUrl;
    private final String apiKey;
    private final String modelName;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public OpenAiCompatVlmClient(String baseUrl, String apiKey, String modelName) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.modelName = modelName;
    }

    @Override
    public String describe(ImageInput image, String question) {
        try {
            ObjectNode body = Json.MAPPER.createObjectNode();
            body.put("model", modelName);
            body.put("temperature", 0.2d);
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role", "user");
            ArrayNode parts = msg.putArray("content");
            parts.addObject().put("type", "text").put("text", question == null ? "描述这张图片。" : question);
            var imgPart = parts.addObject().put("type", "image_url");
            imgPart.putObject("image_url").put("url", image.urlOrDataUrl());

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/chat/completions"))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("vlm http " + resp.statusCode());
            }
            return Json.MAPPER.readTree(resp.body())
                    .path("choices").path(0).path("message").path("content").asText("");
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException("vlm 调用失败: " + e.getMessage(), e);
        }
    }
}
