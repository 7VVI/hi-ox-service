package com.hiox.model.failover;

import com.hiox.common.resilience.CircuitBreaker;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import com.hiox.model.provider.ProviderFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FailoverChainTest {

    /** 脚本化假客户端：按预设脚本决定流式输出或抛错。 */
    static final class ScriptedClient implements ChatModelClient {
        final ModelDescriptor descriptor;
        final Behavior behavior;
        final AtomicInteger attempts = new AtomicInteger();

        enum Mode {OK, FAIL_CONNECT, FAIL_OVERLOAD_ALWAYS, FAIL_MID_STREAM, FAIL_REQUEST_INVALID}

        interface Behavior {
            Mode mode();
        }

        ScriptedClient(String name, Mode fixedMode) {
            this.descriptor = ModelDescriptor.of(name);
            this.behavior = () -> fixedMode;
        }

        ScriptedClient(String name, Behavior behavior) {
            this.descriptor = ModelDescriptor.of(name);
            this.behavior = behavior;
        }

        ScriptedClient(String name, int contextWindow) {
            this.descriptor = new ModelDescriptor(name, contextWindow, false, true,
                    ModelDescriptor.CostTier.MID, ModelDescriptor.Role.NORMAL);
            this.behavior = () -> Mode.OK;
        }

        @Override
        public ModelDescriptor descriptor() {
            return descriptor;
        }

        @Override
        public ChatCallHandle stream(ChatRequest request, Duration firstTokenTimeout, ChatStreamHandler handler) {
            attempts.incrementAndGet();
            switch (behavior.mode()) {
                case OK -> {
                    handler.onEvent(new ChatEvent.ContentDelta("hi from " + descriptor.name()));
                    handler.onEvent(new ChatEvent.Finish(com.hiox.model.chat.FinishReason.STOP,
                            new Usage(1, 1)));
                    handler.onComplete(descriptor, new Usage(1, 1));
                }
                case FAIL_CONNECT ->
                        handler.onError(ProviderFailure.of(ProviderFailure.Kind.CONNECT, descriptor.name(), "refused"));
                case FAIL_OVERLOAD_ALWAYS -> {
                    try {
                        Thread.sleep(5); // 让退避路径真实走到
                    } catch (InterruptedException ignored) {
                    }
                    handler.onError(ProviderFailure.of(ProviderFailure.Kind.OVERLOAD, descriptor.name(), "429"));
                }
                case FAIL_MID_STREAM -> {
                    handler.onEvent(new ChatEvent.ContentDelta("partial-"));
                    handler.onError(ProviderFailure.of(ProviderFailure.Kind.PROTOCOL_VIOLATION,
                            descriptor.name(), "truncated"));
                }
                case FAIL_REQUEST_INVALID ->
                        handler.onError(ProviderFailure.of(ProviderFailure.Kind.REQUEST_INVALID,
                                descriptor.name(), "schema error"));
            }
            return ChatCallHandle.noop();
        }
    }

    /** 事件收集器。 */
    record Collected(List<Object> events, List<Throwable> errors, List<ModelDescriptor> completed)
            implements ChatStreamHandler {
        static Collected create() {
            return new Collected(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        }

        @Override
        public void onEvent(ChatEvent event) {
            events.add(event);
        }

        @Override
        public void onComplete(ModelDescriptor usedModel, Usage usage) {
            completed.add(usedModel);
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }
    }

    private static ChatRequest simpleRequest() {
        return ChatRequest.of(List.of(AgentMessage.user("测试")), null);
    }

    @Test
    void switchesToNextMemberOnConnectFailure_andDeliversOnlyHealthyContent() {
        ScriptedClient primary = new ScriptedClient("primary", ScriptedClient.Mode.FAIL_CONNECT);
        ScriptedClient fallback = new ScriptedClient("fallback-model", ScriptedClient.Mode.OK);
        var chain = FailoverChain.of(primary, fallback);

        Collected out = Collected.create();
        chain.stream(simpleRequest(), Duration.ofSeconds(2), out);

        assertEquals(1, primary.attempts.get(), "CONNECT 类失败不重试同一家，直接转移");
        assertEquals(List.of(), out.errors, "兜底成功则不应有错误外泄");
        assertInstanceOf(ChatEvent.ContentDelta.class, out.events.get(0));
        assertEquals("hi from fallback-model",
                ((ChatEvent.ContentDelta) out.events.get(0)).text());
        assertEquals(fallback.descriptor.name(), out.completed.get(0).name());
        // 失败成员熔断器记录了失败
        assertTrue(chain.members().get(0).breaker.snapshot().failures() >= 1);
    }

    @Test
    void overloadRetriesSameMemberOnceThenSwitches() {
        ScriptedClient flaky = new ScriptedClient("flaky", ScriptedClient.Mode.FAIL_OVERLOAD_ALWAYS);
        ScriptedClient healthy = new ScriptedClient("healthy", ScriptedClient.Mode.OK);
        var chain = FailoverChain.of(flaky, healthy);

        Collected out = Collected.create();
        chain.stream(simpleRequest(), Duration.ofSeconds(2), out);

        assertEquals(2, flaky.attempts.get(), "同一家应退避重试一次");
        assertEquals(1, healthy.attempts.get());
        assertEquals(List.of(), out.errors);
        assertEquals("hi from healthy", ((ChatEvent.ContentDelta) out.events.get(0)).text());
    }

    @Test
    void midStreamFailureLocksMember_surfacesErrorWithPartialOutput() {
        ScriptedClient breaker1 = new ScriptedClient("m1", ScriptedClient.Mode.FAIL_MID_STREAM);
        ScriptedClient never = new ScriptedClient("m2", ScriptedClient.Mode.OK);
        var chain = FailoverChain.of(breaker1, never);

        Collected out = Collected.create();
        chain.stream(simpleRequest(), Duration.ofSeconds(2), out);

        assertEquals(0, never.attempts.get(), "已有内容产出后绝不允许尝试其他成员（防止重复内容）");
        assertEquals(1, out.errors.size(), "错误应上抛交由引擎收尾");
        assertEquals("partial-", ((ChatEvent.ContentDelta) out.events.get(0)).text());
    }

    @Test
    void exhaustsAllMembers_thenNoProviderAvailable() {
        ScriptedClient a = new ScriptedClient("a", ScriptedClient.Mode.FAIL_CONNECT);
        ScriptedClient b = new ScriptedClient("b", ScriptedClient.Mode.FAIL_CONNECT);
        var chain = FailoverChain.of(a, b);

        Collected out = Collected.create();
        chain.stream(simpleRequest(), Duration.ofSeconds(2), out);

        assertEquals(1, out.errors.size());
        assertInstanceOf(NoProviderAvailableException.class, out.errors.get(0));
    }

    @Test
    void requestInvalidDoesNotRetryOthers() {
        ScriptedClient bad = new ScriptedClient("bad", ScriptedClient.Mode.FAIL_REQUEST_INVALID);
        ScriptedClient good = new ScriptedClient("good", ScriptedClient.Mode.OK);
        var chain = FailoverChain.of(bad, good);

        Collected out = Collected.create();
        chain.stream(simpleRequest(), Duration.ofSeconds(2), out);

        assertEquals(1, bad.attempts.get());
        assertEquals(0, good.attempts.get(), "REQUEST_INVALID 转移无意义，不应触碰其他成员");
        assertEquals(1, out.errors.size());
    }

    @ParameterizedTest
    @EnumSource(value = ProviderFailure.Kind.class, names = {"CONTEXT_OVERFLOW", "REQUEST_INVALID"})
    void requestErrorsNeverRetrySwitchOrPolluteBreaker(ProviderFailure.Kind kind) {
        for (boolean emitOutput : new boolean[]{false, true}) {
            var failure = ProviderFailure.of(kind, "primary", "request rejected");
            var attempts = new AtomicInteger();
            var primary = rejectingClient(failure, attempts, emitOutput);
            var fallback = new ScriptedClient("fallback", ScriptedClient.Mode.OK);
            var breaker = new CircuitBreaker("primary", 4, 4, 0.5, Duration.ofMinutes(1));
            breaker.onFailure(); // 已有真实失败，不允许请求错误增加样本稀释失败率
            var before = breaker.snapshot();
            var chain = new FailoverChain(List.of(new FailoverChain.Member(primary, breaker),
                    new FailoverChain.Member(fallback)));

            for (int i = 0; i < 25; i++) {
                var out = Collected.create();
                chain.stream(simpleRequest(), Duration.ofSeconds(2), out);
                assertEquals(i + 1, attempts.get(), "每个请求恰好调用一次，不重试");
                assertEquals(1, out.errors.size());
                assertSame(failure, out.errors.get(0));
                assertTrue(out.completed.isEmpty());
                assertEquals(emitOutput ? 1 : 0, out.events.size());
                assertEquals(before, breaker.snapshot(), "请求级拒绝既不记失败也不记成功");
            }
            assertEquals(0, fallback.attempts.get());
            assertEquals(CircuitBreaker.State.CLOSED, breaker.currentState());
        }
    }

    @ParameterizedTest
    @EnumSource(value = ProviderFailure.Kind.class, names = {"CONTEXT_OVERFLOW", "REQUEST_INVALID"})
    void requestErrorsReleaseHalfOpenProbeWithoutRecordingSamples(ProviderFailure.Kind kind) {
        var failure = ProviderFailure.of(kind, "primary", "request rejected");
        var attempts = new AtomicInteger();
        var primary = rejectingClient(failure, attempts, false);
        var fallback = new ScriptedClient("fallback", ScriptedClient.Mode.OK);
        var breaker = new CircuitBreaker("primary", 4, 1, 0.5, Duration.ZERO);
        breaker.onFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.currentState());
        var chain = new FailoverChain(List.of(new FailoverChain.Member(primary, breaker),
                new FailoverChain.Member(fallback)));

        for (int i = 0; i < 2; i++) {
            var out = Collected.create();
            chain.stream(simpleRequest(), Duration.ofSeconds(2), out);
            assertEquals(1, out.errors.size());
            assertSame(failure, out.errors.get(0));
            assertEquals(CircuitBreaker.State.CLOSED, breaker.currentState());
            assertEquals(0, breaker.snapshot().samples());
            assertEquals(0, breaker.snapshot().failures());
        }
        assertEquals(2, attempts.get(), "下一次请求不能因 HALF_OPEN 试探未释放而跳过主模型");
        assertEquals(0, fallback.attempts.get());
    }

    @Test
    void overflowOnFallbackStopsChainAndLeavesOnlyRealProviderFailureCounted() {
        var primary = new ScriptedClient("primary", ScriptedClient.Mode.FAIL_CONNECT);
        var failure = ProviderFailure.of(ProviderFailure.Kind.CONTEXT_OVERFLOW, "secondary", "prompt too long");
        var attempts = new AtomicInteger();
        var never = new ScriptedClient("never", ScriptedClient.Mode.OK);
        var chain = FailoverChain.of(primary, rejectingClient(failure, attempts, false), never);
        var out = Collected.create();

        chain.stream(simpleRequest(), Duration.ofSeconds(2), out);

        assertEquals(1, primary.attempts.get());
        assertEquals(1, attempts.get());
        assertEquals(0, never.attempts.get());
        assertEquals(1, out.errors.size());
        assertSame(failure, out.errors.get(0));
        assertEquals(1, chain.breakerSnapshots().get(0).failures());
        assertEquals(0, chain.breakerSnapshots().get(1).samples());
    }

    @Test
    void contextWindowUsesSmallestPositiveMemberEvenWhenBreakerIsOpen() {
        var primary = new ScriptedClient("primary", 128_000);
        var fallback = new ScriptedClient("fallback", 8_192);
        var breaker = new CircuitBreaker("fallback", 4, 1, 0.5, Duration.ofMinutes(1));
        breaker.onFailure();
        var chain = new FailoverChain(List.of(new FailoverChain.Member(primary),
                new FailoverChain.Member(fallback, breaker),
                new FailoverChain.Member(new ScriptedClient("unknown", 0)),
                new FailoverChain.Member(new ScriptedClient("unset", -1))));

        assertEquals(128_000, primary.contextWindow(), "默认 SPI 返回 descriptor 窗口");
        assertEquals(8_192, chain.contextWindow());
        assertSame(primary.descriptor(), chain.descriptor(), "主模型元数据不能被保守窗口改写");
        assertSame(primary.descriptor(), chain.primaryDescriptor());
    }

    @Test
    void contextWindowUsesClientOverrideForNestedChain() {
        var inner = FailoverChain.of(new ScriptedClient("large", 128_000), new ScriptedClient("small", 4_096));
        var outer = FailoverChain.of(new ScriptedClient("primary", 64_000), inner);

        assertEquals(4_096, outer.contextWindow());
        assertEquals(128_000, inner.descriptor().contextWindow());
    }

    @Test
    void contextWindowIsUnknownWhenNoMemberHasPositiveWindow() {
        assertEquals(0, FailoverChain.of(new ScriptedClient("zero", 0),
                new ScriptedClient("negative", -1)).contextWindow());
        assertEquals(32_768, FailoverChain.of(new ScriptedClient("single", 32_768)).contextWindow());
    }

    private static ChatModelClient rejectingClient(ProviderFailure failure, AtomicInteger attempts,
                                                  boolean emitOutput) {
        return new ChatModelClient() {
            @Override
            public ModelDescriptor descriptor() {
                return ModelDescriptor.of("rejecting");
            }

            @Override
            public ChatCallHandle stream(ChatRequest request, Duration timeout, ChatStreamHandler handler) {
                attempts.incrementAndGet();
                if (emitOutput) {
                    handler.onEvent(new ChatEvent.ContentDelta("partial"));
                }
                handler.onError(failure);
                return ChatCallHandle.noop();
            }
        };
    }
}
