package com.hiox.server.service.support;

import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 服务端一次性 LLM 调用（后台任务用：图谱抽取 / Wiki 生成 / 本体建议）。
 * 复用 {@link com.hiox.agent.title.LlmTitleGenerator} 的聚合模式：流式请求 + 攒文本，
 * 固定关闭思考（结构化 JSON 输出不需要思考，且避免小预算被思考耗尽）。
 * 走 chatModelClient（模型管理 FailoverChain），与主对话共享供应商熔断与自动降级。
 */
public final class LlmOnce {

    private LlmOnce() {
    }

    /**
     * 单轮补全：system + user 两条消息，返回完整文本。
     *
     * @param firstTokenTimeout 首字超时（超时看门狗会掐断底层连接）
     * @param wallTimeout       总墙钟预算
     * @throws Exception 模型错误 / 超时 / 空输出（调用方按失败重试）
     */
    public static String complete(ChatModelClient chat, String system, String user,
                                  int maxTokens, double temperature,
                                  Duration firstTokenTimeout, Duration wallTimeout) throws Exception {
        ChatRequest req = new ChatRequest(
                List.of(AgentMessage.system(system), AgentMessage.user(user)),
                List.of(), temperature, maxTokens,
                Map.of("thinking", Map.of("type", "disabled")));
        Accumulator run = new Accumulator();
        ChatCallHandle handle = chat.stream(req, firstTokenTimeout, run);
        // 只在超时/中断路径由 await 触发取消；正常完成由客户端自行收尾，不重复 close。
        run.await(wallTimeout.toMillis(), handle::close);
        if (run.error != null) {
            throw run.error instanceof Exception e ? e : new IllegalStateException(run.error.getMessage(), run.error);
        }
        if (run.finishReason == FinishReason.LENGTH) throw new IllegalStateException("llm 输出被长度上限截断");
        String text = run.text.toString();
        if (text.isBlank()) {
            throw new IllegalStateException("llm 空输出(finish=" + run.finishReason + ")");
        }
        return text;
    }

    /** 单轮请求聚合器：只攒文本与终态，无事件外发。 */
    private static final class Accumulator implements ChatStreamHandler {

        final StringBuilder text = new StringBuilder();
        volatile Throwable error;
        volatile FinishReason finishReason;
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        @Override
        public synchronized void onEvent(ChatEvent event) {
            if (done.isDone()) return;
            if (event instanceof ChatEvent.ContentDelta d) {
                text.append(d.text());
            } else if (event instanceof ChatEvent.Finish f) {
                this.finishReason = f.reason();
            }
        }

        @Override
        public synchronized void onComplete(ModelDescriptor usedModel, Usage usage) {
            done.complete(null);
        }

        @Override
        public synchronized void onError(Throwable t) {
            if (done.isDone()) return;
            this.error = t;
            done.complete(null);
        }

        void await(long wallMs, Runnable cancelAction) {
            try {
                done.get(wallMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                onError(new IllegalStateException("llm 调用超时"));
                cancelAction.run();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                onError(new IllegalStateException("interrupted", ie));
                cancelAction.run();
            } catch (ExecutionException ee) {
                onError(ee.getCause() != null ? ee.getCause() : ee);
            }
        }
    }
}
