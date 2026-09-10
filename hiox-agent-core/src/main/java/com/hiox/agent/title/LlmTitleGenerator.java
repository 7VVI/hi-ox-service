package com.hiox.agent.title;

import com.hiox.common.spi.Capability;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * LLM 会话标题生成（走模型兜底链，与主对话共享供应商熔断）。
 * 单轮小请求：系统约束"≤16 字标题、直接输出"，取首个 turn 的用户消息作输入。
 */
@Capability(value = TitleGenerator.class, priority = 10)
public final class LlmTitleGenerator implements TitleGenerator {

    private static final Logger log = LoggerFactory.getLogger(LlmTitleGenerator.class);

    private static final String SYSTEM_PROMPT =
            "你是会话标题生成器。根据用户首条消息生成一个不超过12个字的简体中文标题，"
                    + "概括用户的意图或主题；直接输出标题本身，不要引号、句尾标点或任何解释。";
    private static final int PROMPT_PREVIEW_CHARS = 500;
    private static final int TITLE_MAX_CHARS = 12;

    private final ChatModelClient modelChain;

    public LlmTitleGenerator(ChatModelClient modelChain) {
        this.modelChain = modelChain;
    }

    @Override
    public String name() {
        return "llm-title";
    }

    @Override
    public String generateTitle(String firstTurnText, Duration timeout) throws Exception {
        // 标题生成固定关闭思考（按调用覆盖，不挂钩供应商 thinking 配置）：
        // 思考对 12 字标题毫无收益，还会拖慢首字、耗尽小预算导致空正文。
        // thinking.type=disabled 为 DeepSeek v4 / 智谱 GLM / 通义的通用关闭形态。
        ChatRequest req = new ChatRequest(
                List.of(AgentMessage.system(SYSTEM_PROMPT), AgentMessage.user(preview(firstTurnText))),
                List.of(), 0.3d, 128,
                Map.of("thinking", Map.of("type", "disabled")));
        Accumulator run = new Accumulator();
        ChatCallHandle handle = modelChain.stream(req, timeout, run);
        run.await(timeout.toMillis(), handle::close);
        if (run.error != null) {
            throw run.error instanceof Exception e ? e : new IllegalStateException(run.error.getMessage(), run.error);
        }
        String title = sanitize(run.text.toString());
        if (title.isBlank()) {
            throw new IllegalStateException("llm 返回空标题(finish=" + run.finishReason
                    + ", len=" + run.text.length() + ")");
        }
        log.debug("[title:llm] '{}' <= '{}'", title, preview(firstTurnText));
        return title;
    }

    /** 清洗模型输出：只取首行，去包裹引号与句尾标点，限长。 */
    static String sanitize(String raw) {
        if (raw == null) {
            return "";
        }
        String line = raw.strip().split("\n", 2)[0].strip();
        line = line.replaceAll("^[\"'“”‘’『』【】《》\\s]+", "")
                .replaceAll("[\"'“”‘’『』【】《》。．.\\s]+$", "");
        return line.length() <= TITLE_MAX_CHARS ? line : line.substring(0, TITLE_MAX_CHARS);
    }

    private static String preview(String text) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return t.length() <= PROMPT_PREVIEW_CHARS ? t : t.substring(0, PROMPT_PREVIEW_CHARS);
    }

    /** 单轮标题请求的聚合器：只攒文本与终态，无事件外发。 */
    private static final class Accumulator implements ChatStreamHandler {

        final StringBuilder text = new StringBuilder();
        volatile Throwable error;
        volatile FinishReason finishReason;
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        @Override
        public void onEvent(ChatEvent event) {
            if (event instanceof ChatEvent.ContentDelta d) {
                text.append(d.text());
            } else if (event instanceof ChatEvent.Finish f) {
                this.finishReason = f.reason();
            }
        }

        @Override
        public void onComplete(ModelDescriptor usedModel, Usage usage) {
            done.complete(null);
        }

        @Override
        public void onError(Throwable t) {
            this.error = t;
            done.complete(null);
        }

        void await(long wallMs, Runnable cancelAction) {
            try {
                done.get(wallMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                if (error == null) {
                    error = new IllegalStateException("llm title timeout");
                }
                cancelAction.run();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (error == null) {
                    error = new IllegalStateException("interrupted", ie);
                }
                cancelAction.run();
            } catch (ExecutionException ee) {
                if (error == null) {
                    error = ee.getCause() != null ? ee.getCause() : ee;
                }
            }
        }
    }
}