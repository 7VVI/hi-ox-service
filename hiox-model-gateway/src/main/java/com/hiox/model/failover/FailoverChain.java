package com.hiox.model.failover;

import com.hiox.common.resilience.Backoff;
import com.hiox.common.resilience.CircuitBreaker;
import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import com.hiox.model.provider.ProviderFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 模型兜底链（R6 兜底模型 / R9 高可用的核心）。
 *
 * <pre>
 * 配置示例: primary=qwen-max → secondary=deepseek-v3 → fallback=qwen-turbo(FALLBACK)
 * </pre>
 *
 * 转移规则：
 * 1. 每个成员独立 {@link CircuitBreaker}，OPEN 成员直接跳过；
 * 2. 仅当"尚未向下游派发任何事件"时才允许静默切换成员——上层绝不会看到重复内容；
 *    一旦有内容产出，锁死当前成员，后续失败原样上抛交由引擎做已生成文本的收尾安抚
 *    （中段接管续写为 P2 增强，见架构文档 §7.4）；
 * 3. OVERLOAD：同一家退避重试一次，仍失败换下一家；
 * 4. REQUEST_INVALID / CONTEXT_OVERFLOW：不计供应商失败，不重试、不转移，直接终态上抛；
 * 5. 全部成员耗尽 → onError(NoProviderAvailableException)，引擎启用静态应答器兜底。
 */
public final class FailoverChain implements ChatModelClient {

    private static final Logger log = LoggerFactory.getLogger(FailoverChain.class);

    private final List<Member> members;
    private final int maxOverloadRetryPerMember;

    public FailoverChain(List<Member> members) {
        if (members == null || members.isEmpty()) {
            throw new IllegalArgumentException("FailoverChain 至少需要一个模型成员");
        }
        this.members = List.copyOf(members);
        this.maxOverloadRetryPerMember = 1;
    }

    public static FailoverChain of(ChatModelClient... clients) {
        return new FailoverChain(java.util.Arrays.stream(clients).map(Member::new).toList());
    }

    @Override
    public ModelDescriptor descriptor() {
        return members.get(0).client.descriptor();
    }

    @Override
    public int contextWindow() {
        return members.stream().mapToInt(m -> m.client.contextWindow())
                .filter(window -> window > 0).min().orElse(0);
    }

    public ModelDescriptor primaryDescriptor() {
        return descriptor();
    }

    public List<Member> members() {
        return members;
    }

    @Override
    public ChatCallHandle stream(ChatRequest request, Duration firstTokenTimeout, ChatStreamHandler downstream) {
        ChainController controller = new ChainController(request, firstTokenTimeout, downstream);
        controller.begin(0);
        return controller;
    }

    /** 链上所有成员熔断快照（运维端点用）。 */
    public List<CircuitBreaker.Snapshot> breakerSnapshots() {
        return members.stream().map(m -> m.breaker.snapshot()).toList();
    }

    /**
     * 单次调用链控制器：持有切换状态机，本身作为对外句柄转发 close。
     */
    private final class ChainController implements ChatCallHandle, ChatStreamHandler {

        private final ChatRequest request;
        private final Duration firstTokenTimeout;
        private final ChatStreamHandler downstream;

        private final AtomicBoolean committed = new AtomicBoolean(false); // 已有事件外发 → 锁死成员
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicReference<ChatCallHandle> activeCall = new AtomicReference<>(ChatCallHandle.noop());

        private volatile int memberIdx = -1;
        private int overloadRetriesOnCurrent = 0;

        ChainController(ChatRequest request, Duration firstTokenTimeout, ChatStreamHandler downstream) {
            this.request = request;
            this.firstTokenTimeout = firstTokenTimeout;
            this.downstream = downstream;
        }

        void begin(int fromIdx) {
            attempt(fromIdx, null);
        }

        @Override
        public void onEvent(ChatEvent event) {
            if (committed.compareAndSet(false, true)) {
                Member m = members.get(memberIdx);
                log.debug("[failover] '{}' producing output, switching locked", m.name);
            }
            downstream.onEvent(event);
        }

        @Override
        public void onComplete(ModelDescriptor usedModel, Usage usage) {
            if (memberIdx >= 0) {
                members.get(memberIdx).success();
            }
            downstream.onComplete(usedModel, usage);
        }

        @Override
        public void onError(Throwable error) {
            if (closed.get()) {
                return; // 外部已放弃（看门狗关闭），静默
            }
            if (error instanceof ProviderFailure pf
                    && (pf.kind() == ProviderFailure.Kind.CONTEXT_OVERFLOW
                    || pf.kind() == ProviderFailure.Kind.REQUEST_INVALID)) {
                if (memberIdx >= 0) {
                    members.get(memberIdx).requestRejected();
                }
                downstream.onError(error);
                return;
            }
            boolean hasOutput = committed.get();
            if (memberIdx >= 0) {
                members.get(memberIdx).failure();
            }
            if (hasOutput) {
                // 内容已在产出中：不切换，把错误交给引擎做部分收尾
                Member m = members.get(Math.max(0, memberIdx));
                log.warn("[failover] mid-stream failure on '{}', handing partial output to engine", m.name);
                downstream.onError(error);
                return;
            }
            route(error);
        }

        // ---- 未提交阶段的错误路由 ----

        private void route(Throwable error) {
            ProviderFailure pf = error instanceof ProviderFailure p ? p : null;
            int idx = Math.max(0, memberIdx);

            if (pf == null) {
                downstream.onError(error); // 引擎统一翻译为 Degraded
                return;
            }
            if (pf.kind() == ProviderFailure.Kind.OVERLOAD && overloadRetriesOnCurrent < maxOverloadRetryPerMember) {
                overloadRetriesOnCurrent++;
                long delayMs = Backoff.defaultDelayMs(1, ThreadLocalRandom.current());
                log.warn("[failover] '{}' overloaded, retry same member in {}ms", members.get(idx).name, delayMs);
                sleepQuietly(delayMs);
                if (!closed.get() && members.get(idx).breaker.tryAcquire()) {
                    attempt(idx, null);
                    return;
                }
            }
            attempt(idx + 1, pf);
        }

        /** 从 idx 发起尝试；越界即全链耗尽。causeOnly 用于日志与最终归因。 */
        private void attempt(int idx, Throwable lastCause) {
            if (closed.get()) {
                return;
            }
            if (idx >= members.size()) {
                log.warn("[failover] exhausted {} members", members.size());
                downstream.onError(new NoProviderAvailableException(
                        "no healthy model provider left" + (lastCause == null ? "" : "; last: " + lastCause.getMessage())));
                return;
            }
            Member m = members.get(idx);
            if (!m.breaker.tryAcquire()) {
                attempt(idx + 1, lastCause);
                return;
            }
            if (idx != memberIdx) {
                overloadRetriesOnCurrent = 0; // 换到新成员时清零同成员重试计数
            }
            memberIdx = idx;
            ChatCallHandle handle = m.client.stream(request, firstTokenTimeout, this);
            activeCall.set(handle);
        }

        @Override
        public void close() {
            closed.set(true);
            activeCall.get().close();
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 一个链成员 = 客户端 + 熔断器。 */
    public static final class Member {

        final String name;
        final ChatModelClient client;
        final CircuitBreaker breaker;

        public Member(ChatModelClient client) {
            this(client, new CircuitBreaker(client.descriptor().name()));
        }

        public Member(ChatModelClient client, CircuitBreaker breaker) {
            this.name = client.descriptor().name();
            this.client = client;
            this.breaker = breaker;
        }

        void success() {
            breaker.onSuccess();
        }

        void failure() {
            breaker.onFailure();
        }

        void requestRejected() {
            synchronized (breaker) {
                // HALF_OPEN 的 onSuccess 只复位而不计样本，释放已响应的试探，避免永久卡住。
                if (breaker.currentState() == CircuitBreaker.State.HALF_OPEN) {
                    breaker.onSuccess();
                }
            }
        }

        public CircuitBreaker breaker() {
            return breaker;
        }

        public String name() {
            return name;
        }

        public ChatModelClient client() {
            return client;
        }
    }
}
