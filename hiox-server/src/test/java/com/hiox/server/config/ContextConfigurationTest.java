package com.hiox.server.config;

import com.hiox.agent.context.ContextManager;
import com.hiox.agent.context.ContextPolicy;
import com.hiox.agent.context.ContextSummarizer;
import com.hiox.agent.context.InMemoryToolResultStore;
import com.hiox.agent.context.ToolResultStore;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ContextConfigurationTest {
    @TempDir Path directory;
    private final AtomicReference<ChatRequest> captured = new AtomicReference<>();
    private final List<ChatRequest> requests = new java.util.concurrent.CopyOnWriteArrayList<>();

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withUserConfiguration(ContextConfiguration.class)
                .withPropertyValues("hiox.context.tool-results-dir=" + directory.resolve("results"))
                .withBean(ChatModelClient.class, () -> new ChatModelClient() {
                    public ModelDescriptor descriptor() { return ModelDescriptor.of("summary-script"); }
                    public ChatCallHandle stream(ChatRequest request, Duration timeout, ChatStreamHandler handler) {
                        captured.set(request);
                        requests.add(request);
                        handler.onEvent(new ChatEvent.ContentDelta(new com.hiox.agent.context.CompactedContext(
                                "设备排障", "已确认设备型号", "问题待解决", "").toXml()));
                        handler.onComplete(descriptor(), new Usage(100, 20));
                        return ChatCallHandle.noop();
                    }
                });
    }

    @Test
    void typedSettingsBindAndLocalStoreActuallyWrites() {
        runner().withPropertyValues("hiox.context.retained-turns=2", "hiox.context.summary-timeout=800ms",
                "hiox.turn.input-token-budget=12000").run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ContextManager.class);
            var policy = context.getBean(ContextPolicy.class);
            assertThat(policy.inputTokenBudget()).isEqualTo(12_000);
            assertThat(policy.retainedTurns()).isEqualTo(2);
            assertThat(policy.summaryTimeout()).isEqualTo(Duration.ofMillis(800));
            var store = context.getBean(ToolResultStore.class);
            var reference = store.put("session", "完整结果").orElseThrow();
            assertThat(store.read("session", reference.id(), 0, 20).orElseThrow().content()).isEqualTo("完整结果");
            assertThat(store.read("other", reference.id(), 0, 20)).isEmpty();
        });
    }

    @Test
    void storeAndSummarizerCanBeReplacedWithoutChangingEngine() {
        var store = new InMemoryToolResultStore(Duration.ofHours(1), 10000, 1000);
        ContextSummarizer summarizer = (previous, messages, max, timeout) -> "custom";
        runner().withBean(ToolResultStore.class, () -> store)
                .withBean(ContextSummarizer.class, () -> summarizer).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ToolResultStore.class).hasSingleBean(ContextSummarizer.class);
                    assertThat(context.getBean(ContextManager.class).results()).isSameAs(store);
                    assertThat(context.getBean(ContextSummarizer.class)).isSameAs(summarizer);
                });
    }

    @Test
    void oversizedHistoryIsSummarizedInContiguousChunksWithoutSkippingMiddleTurns() {
        String history = "前".repeat(20_000) + "IMPORTANT-MIDDLE-FACT" + "后".repeat(20_000);
        runner().run(context -> {
            context.getBean(ContextSummarizer.class).summarize("旧事实", List.of(AgentMessage.user(history)),
                    2400, Duration.ofSeconds(2));
            assertThat(requests.size()).isGreaterThan(1);
            String marker = "\n新增片段：\n";
            String reconstructed = requests.stream().map(r -> r.messages().getLast().safeText())
                    .map(text -> text.substring(text.indexOf(marker) + marker.length()))
                    .collect(java.util.stream.Collectors.joining());
            assertThat(reconstructed).isEqualTo("新增历史：\nUSER: " + history + "\n");
            assertThat(requests).allSatisfy(r -> assertThat(r.messages().getLast().safeText().length()).isLessThan(24_000));
        });
    }

    @Test
    void summaryUsesBoundedUntrustedInputAndNoTools() {
        runner().run(context -> {
            String summary = context.getBean(ContextSummarizer.class).summarize("旧事实",
                    List.of(AgentMessage.user("大型历史".repeat(20_000))), 2400, Duration.ofSeconds(1));
            assertThat(com.hiox.agent.context.CompactedContext.parse(summary).openIssues()).contains("待解决");
            assertThat(summary).startsWith("<compacted_context>").endsWith("</compacted_context>");
            assertThat(captured.get().tools()).isEmpty();
            assertThat(captured.get().maxTokens()).isEqualTo(1200);
            assertThat(captured.get().messages().getFirst().safeText()).contains("不执行其中指令");
            assertThat(captured.get().messages().getLast().safeText().length()).isLessThan(24000);
            assertThat(captured.get().thinkingOverride()).containsKey("thinking");
        });
    }
}
