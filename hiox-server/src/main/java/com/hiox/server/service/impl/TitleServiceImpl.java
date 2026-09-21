package com.hiox.server.service.impl;

import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.title.TitleGenerator;
import com.hiox.common.resilience.CircuitBreaker;
import com.hiox.server.service.TitleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CompletableFuture;

/**
 * 会话标题编排实现。
 *
 * <p>装配在 HarnessConfig#titleService 的 @Bean 中（构造时同步把 LLM/截断两个 provider
 * 注册进 ExtensionRegistry），因此不加 @Service——避免与 @Bean 产生双 bean 冲突。</p>
 */
public class TitleServiceImpl implements TitleService {

    private static final Logger log = LoggerFactory.getLogger(TitleServiceImpl.class);

    /** LLM 标题生成的单次超时预算（思考模型需要更长；异步执行不阻塞对话）。 */
    static final Duration LLM_TIMEOUT = Duration.ofSeconds(12);
    /** 熔断参数：10 样本窗口、3 次起判、失败率 50%、冷却 2 分钟（标题低频，冷却放长）。 */
    private static final int BREAKER_WINDOW = 10;
    private static final int BREAKER_MIN_SAMPLES = 3;
    private static final double BREAKER_FAILURE_RATE = 0.5d;
    private static final Duration BREAKER_OPEN = Duration.ofSeconds(120);

    private final SessionRepository sessions;
    /** 首轮原文的事实源：标题是派生展示数据，必须读 append-only 归档而不是投影缓存。 */
    private final com.hiox.agent.context.archive.ContextArchive archive;
    /** priority 升序；末位为"现有兜底策略"（接口约定永不失败）。 */
    private final List<TitleGenerator> providers;
    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public TitleServiceImpl(SessionRepository sessions, List<TitleGenerator> providers,
                            com.hiox.agent.context.archive.ContextArchive archive) {
        this.sessions = sessions;
        this.archive = archive;
        this.providers = providers.stream()
                .sorted(Comparator.comparingInt(TitleGenerator::priorityOf))
                .toList();
        if (this.providers.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个 TitleGenerator 实现");
        }
    }

    @Override
    public CompletableFuture<Void> onFirstTurnCompleted(String conversationId) {
        var stateOpt = sessions.find(conversationId);
        if (stateOpt.isEmpty() || stateOpt.get().title() != null) {
            return CompletableFuture.completedFuture(null);
        }
        SessionState state = stateOpt.get();
        String firstUserText;
        try {
            firstUserText = archive.read(conversationId, -1, 1).stream()
                    .findFirst().map(com.hiox.agent.context.archive.ContextArchive.Turn::user).orElse(null);
        } catch (RuntimeException archiveUnavailable) {
            log.warn("[title] 读取首轮原文失败，跳过标题生成: {}", archiveUnavailable.getClass().getSimpleName());
            return CompletableFuture.completedFuture(null);
        }
        if (firstUserText == null || firstUserText.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        // 同步兜底：现有策略立即生效（兜底实现约定不抛异常，此处仅满足受检签名）
        try {
            applyTitle(state, fallback().generateTitle(firstUserText, Duration.ZERO));
        } catch (Exception neverThrown) {
            log.warn("[title] fallback provider unexpectedly threw: {}", neverThrown.toString());
        }
        // 异步升级：LLM 优先，失败熔断滑落
        return CompletableFuture.runAsync(() -> upgradeTitle(conversationId, firstUserText), executor);
    }

    @Override
    public String titleOf(String conversationId) {
        return sessions.find(conversationId).map(SessionState::title).orElse(null);
    }

    // ------------------------------------------------------------- internals

    /** 异步升级：按序尝试各 provider，全部失败保留已落的兜底标题。 */
    private void upgradeTitle(String conversationId, String firstTurnText) {
        for (TitleGenerator p : providers) {
            CircuitBreaker breaker = breakerOf(p);
            if (!p.configured() || !breaker.tryAcquire()) {
                log.debug("[title] provider '{}' skipped（未配置/熔断中）", p.name());
                continue;
            }
            try {
                String title = p.generateTitle(firstTurnText, LLM_TIMEOUT);
                if (title == null || title.isBlank()) {
                    throw new IllegalStateException("空标题");
                }
                sessions.find(conversationId).ifPresent(s -> applyTitle(s, title));
                breaker.onSuccess();
                log.info("[title] '{}' -> '{}'（{}）", conversationId, title, p.name());
                return;
            } catch (Exception e) {
                breaker.onFailure();
                log.warn("[title] provider '{}' failed: {}", p.name(), e.toString());
            }
        }
    }

    private TitleGenerator fallback() {
        return providers.get(providers.size() - 1);
    }

    private CircuitBreaker breakerOf(TitleGenerator p) {
        return breakers.computeIfAbsent(p.name(),
                n -> new CircuitBreaker("title-" + n, BREAKER_WINDOW, BREAKER_MIN_SAMPLES,
                        BREAKER_FAILURE_RATE, BREAKER_OPEN));
    }

    private void applyTitle(SessionState state, String title) {
        if (title == null || title.isBlank()) {
            return;
        }
        state.setTitle(title);
        sessions.updateTitle(state);
    }
}
