package com.hiox.media.asr;

import com.hiox.common.HioxException;
import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * 阿里云录文文件极速版骨架（apiKeyEnv=ALIYUN_ASR_KEY）。
 * 说明：完整签名与轮询任务协议见阿里文档，此处给出可编译的接入位；
 * 上线前补齐 SubmitTask/GetTaskResult 两步（TODO P1）。
 */
@Capability(value = AsrProvider.class, priority = 10)
public final class AliyunParaformerFileProvider implements AsrProvider {

    private static final Logger log = LoggerFactory.getLogger(AliyunParaformerFileProvider.class);
    static final String API_KEY_ENV = "ALIYUN_ASR_KEY";

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Override
    public String name() {
        return "aliyun-paraformer";
    }

    @Override
    public boolean configured() {
        String k = System.getenv(API_KEY_ENV);
        return k != null && !k.isBlank();
    }

    @Override
    public String transcribeSync(byte[] audio, AudioMeta meta, Duration timeout) throws Exception {
        if (!configured()) {
            throw new HioxException(com.hiox.common.ErrorCode.INTERNAL_ERROR,
                    "aliyun asr 未配置 ALIYUN_ASR_KEY");
        }
        // TODO(P1): 实现 dashscope 文件转写两段式协议
        log.warn("[asr:aliyun] 协议尚未实现，回退由编排器处理");
        throw new HioxException(com.hiox.common.ErrorCode.RETRIEVAL_UNAVAILABLE,
                "aliyun asr protocol pending");
    }

    /** 供连通性自检复用的通用 POST。 */
    HttpResponse<String> post(String url, byte[] body, Duration timeout) throws Exception {
        var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(timeout)
                .header("Authorization", "Bearer " + System.getenv(API_KEY_ENV))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
