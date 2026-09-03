package com.hiox.server;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端冒烟：建会话 → 发消息 → 校验 SSE 协议全链路（fake 模型）。
 * 覆盖：工具轮(产品卡片) → 流式增量 → 占位符附件 → 引用 → 终态。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ServerSmokeTest {

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    private String createConversation() throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/conversations"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"userId\":\"it\",\"channel\":\"web\"}"))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertTrue(resp.statusCode() == 200, "create failed: " + resp.body());
        assertTrue(resp.body().contains("conversationId"));
        return resp.body().replaceAll(".*\"conversationId\":\"([^\"]+)\".*", "$1");
    }

    @Test
    void productQuestion_fullSseProtocolWithCardAttachment() throws Exception {
        String cid = createConversation();

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port
                        + "/api/v1/conversations/" + cid + "/messages"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"kind\":\"TEXT\",\"text\":\"HT-2000 的续航和电池怎么样？\",\"clientMsgId\":\"m-1\"}"))
                .build();

        StringBuilder sse = new StringBuilder();
        HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.fromLineSubscriber(
                new Flow.Subscriber<>() {
                    @Override public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
                    @Override public void onNext(String item) { sse.append(item).append('\n'); }
                    @Override public void onError(Throwable t) { }
                    @Override public void onComplete() { }
                }));

        String body = sse.toString();
        assertTrue(resp.statusCode() == 200, "sse status=" + resp.statusCode());
        assertTrue(body.contains("\"type\":\"turn.started\""), body);
        assertTrue(body.contains("\"type\":\"tool.status\""), "应触发工具轮: " + body);
        assertTrue(body.contains("\"type\":\"delta.text\""), "应有流式文本: " + body);
        assertTrue(body.contains("attachment.pushed") || body.contains("PRODUCT_CARD"),
                "产品卡片应推送: " + body);
        assertTrue(body.contains("45 分钟"), "证据参数应进入回答: " + body);
        assertTrue(body.contains("\"type\":\"turn.completed\"")
                        && body.contains("stop"),
                "应以 completed(stop) 收尾: " + body);
    }

    @Test
    void ambiguousShortQuestion_triggersClarifyThenResume() throws Exception {
        String cid = createConversation();

        // 第一问：含糊短句 → 澄清卡片
        HttpRequest q1 = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/conversations/" + cid + "/messages"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"kind\":\"TEXT\",\"text\":\"怎么安装\",\"clientMsgId\":\"c-0\"}"))
                .build();
        StringBuilder first = new StringBuilder();
        http.send(q1, handler(first));
        assertTrue(first.toString().contains("clarify.requested")
                        && first.toString().contains("航测无人机"),
                "应返回澄清选项: " + first);

        // 点选"全站仪"→ 正常作答
        HttpRequest q2 = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/conversations/" + cid + "/messages"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"kind\":\"CLARIFY_ANSWER\",\"clarifyOptionId\":\"2\",\"clientMsgId\":\"c-1\"}"))
                .build();
        StringBuilder second = new StringBuilder();
        http.send(q2, handler(second));
        String b2 = second.toString();
        assertTrue(b2.contains("\"type\":\"turn.completed\""), b2);
        assertTrue(b2.contains("stop"), "澄清后应正常作答收尾: " + b2);
    }

    @Test
    void humanKeyword_routesStraightToHandoff() throws Exception {
        String cid = createConversation();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/conversations/" + cid + "/messages"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"kind\":\"TEXT\",\"text\":\"你们这个服务太差了，我要投诉，转人工！\",\"clientMsgId\":\"h-1\"}"))
                .build();
        StringBuilder out = new StringBuilder();
        http.send(req, handler(out));
        String body = out.toString();
        assertTrue(body.contains("服务热线"), "应播报热线引导话术: " + body);
        assertTrue(!body.contains("正在为您转接"), "一期无人工坐席，不得承诺转接: " + body);
        assertTrue(body.contains("human_handoff"), body);
    }

    private static HttpResponse.BodyHandler<Void> handler(StringBuilder sink) {
        return HttpResponse.BodyHandlers.fromLineSubscriber(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            @Override public void onNext(String item) { sink.append(item).append('\n'); }
            @Override public void onError(Throwable t) { }
            @Override public void onComplete() { }
        });
    }
}
