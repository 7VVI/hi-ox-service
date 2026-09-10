package com.hiox.server.service;

import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.title.TitleGenerator;
import com.hiox.common.resilience.CircuitBreaker;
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
 * 会话标题编排：首个 turn 完成后触发。
 *
 * <ul>
 *   <li><b>同步兜底</b>：立即用现有策略（末位 provider，永不失败）落标题，保证标题立即可用；</li>
 *   <li><b>异步升级</b>：按 priority 升序逐家尝试（LLM 总结优先），每家独立熔断——
 *       连续失败打开熔断后直接跳过，标题滑落回兜底策略，冷却后放试探恢复；</li>
 *   <li>已持有标题的会话幂等跳过，不重复生成。</li>
 * </ul>
 */
@Service
public class TitleService {

    private static final Logger log = LoggerFactory.getLogger(TitleService.class);

    /** LLM 标题生成的单次超时预算（思考模型需要更长；异步执行不阻塞对话）。 */
    static final Duration LLM_TIMEOUT = Duration.ofSeconds(12);
    /** 熔断参数：10 样本窗口、3 次起判、失败率 50%、冷却 2 分钟（标题低频，冷却放长）。 */
    private static final int BREAKER_WINDOW = 10;
    private static final int BREAKER_MIN_SAMPLES = 3;
    private static final double BREAKER_FAILURE_RATE = 0.5d;
    private static final Duration BREAKER_OPEN = Duration.ofSeconds(120);

    private final SessionRepository sessions;
    /** priority 升序；末位为"现有兜底策略"（接口约定永不失败）。 */
    private final List<TitleGenerator> providers;
    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public TitleService(SessionRepository sessions, List<TitleGenerator> providers) {
        this.sessions = sessions;
        this.providers = providers.stream()
                .sorted(Comparator.comparingInt(TitleGenerator::priorityOf))
                .toList();
        if (this.providers.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个 TitleGenerator 实现");
        }
    }

    /**
     * 首个 turn 完成后调用（幂等）。
     *
     * @return 标题升级任务；生产调用方可忽略，测试可等待
     */
    public CompletableFuture<Void> onFirstTurnCompleted(String conversationId) {
        var stateOpt = sessions.find(conversationId);
        if (stateOpt.isEmpty() || stateOpt.get().title() != null) {
            return CompletableFuture.completedFuture(null);
        }
        SessionState state = stateOpt.get();
        var firstTurn = state.history().peekFirst();
        if (firstTurn == null) {
            return CompletableFuture.completedFuture(null);
        }
        // 同步兜底：现有策略立即生效（兜底实现约定不抛异常，此处仅满足受检签名）
        try {
            applyTitle(state, fallback().generateTitle(firstTurn.userPreview(), Duration.ZERO));
        } catch (Exception neverThrown) {
            log.warn("[title] fallback provider unexpectedly threw: {}", neverThrown.toString());
        }
        // 异步升级：LLM 优先，失败熔断滑落
        return CompletableFuture.runAsync(() -> upgradeTitle(conversationId, firstTurn.userPreview()), executor);
    }

    /** 当前标题（未生成时为 null）。 */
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