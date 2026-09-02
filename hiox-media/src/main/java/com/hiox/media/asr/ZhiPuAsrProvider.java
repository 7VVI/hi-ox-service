package com.hiox.media.asr;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.common.HioxException;
import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

/**
 * 智谱 glm-asr 语音识别（api key 环境变量 ZHIPU_API_KEY，BigModel /audio/transcriptions）。
 * 整段录音转写（≤60s）：multipart 上传 {model, file}，响应取 choices[0].message.content 或 text。
 * 失败抛异常交由 {@link AsrDispatcher} 切换下一家并熔断；未配 key 时直接上报未配置。
 */
@Capability(value = AsrProvider.class, priority = 20)
public final class ZhiPuAsrProvider implements AsrProvider {

    private static final Logger log = LoggerFactory.getLogger(ZhiPuAsrProvider.class);

    static final String API_KEY_ENV = "ZHIPU_API_KEY";
    private static final URI ENDPOINT =
            URI.create("https://open.bigmodel.cn/api/paas/v4/audio/transcriptions");
    private static final String MODEL = "glm-asr";

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Override
    public String name() {
        return "zhipu-glm-asr";
    }

    @Override
    public boolean configured() {
        return envKey() != null && !envKey().isBlank();
    }

    private static String envKey() {
        return System.getenv(API_KEY_ENV);
    }

    @Override
    public String transcribeSync(byte[] audio, AudioMeta meta, Duration timeout) throws Exception {
        if (!configured()) {
            throw new HioxException(com.hiox.common.ErrorCode.INTERNAL_ERROR,
                    "智谱 ASR 未配置 ZHIPU_API_KEY");
        }
        String boundary = "----------hiox" + Long.toHexString(System.nanoTime());
        byte[] body = MultipartForm.build(boundary, List.of(
                MultipartForm.Part.text("model", MODEL),
                MultipartForm.Part.file("file", "audio." + ext(meta.format()),
                        mediaType(meta.format()), audio)));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(ENDPOINT)
                .header("Authorization", "Bearer " + envKey())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            log.warn("[asr:zhipu] http {}: {}", resp.statusCode(), snippet(resp.body()));
            throw new HioxException(com.hiox.common.ErrorCode.RETRIEVAL_UNAVAILABLE,
                    "zhipu asr http " + resp.statusCode());
        }
        return parse(com.hiox.common.Json.MAPPER.readTree(resp.body()));
    }

    /** 响应协议：chat 风格 choices[0].message.content 为主，兼容官方直出 {"text": "..."}。 */
    static String parse(JsonNode root) {
        JsonNode content = root.path("choices").path(0).path("message").path("content");
        if (content.isTextual() && !content.asText().isBlank()) {
            return content.asText();
        }
        return root.path("text").asText("");
    }

    private static String mediaType(String format) {
        return switch (format == null ? "wav" : format.toLowerCase()) {
            case "mp3" -> "audio/mpeg";
            case "m4a" -> "audio/mp4";
            case "ogg" -> "audio/ogg";
            default -> "audio/wav";
        };
    }

    private static String ext(String format) {
        String f = format == null ? "wav" : format.toLowerCase();
        return switch (f) {
            case "mp3", "m4a", "ogg" -> f;
            default -> "wav";
        };
    }

    private static String snippet(String s) {
        return s == null || s.isBlank() ? "(空响应)" : s.substring(0, Math.min(200, s.length()));
    }
}