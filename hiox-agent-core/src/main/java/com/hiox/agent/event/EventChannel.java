package com.hiox.agent.event;

import com.hiox.agent.rollout.RolloutStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 会话级事件总线。三个消费者互不影响（persist-first + 逐订阅者异常隔离）：
 * <ol>
 *   <li>RolloutStore：持久优先，保证断线可重放、重启可恢复（codex rollout 思想）；</li>
 *   <li>SSE 出口：推送给当前连接的前端；</li>
 *   <li>TraceExporter 等旁路观察者。</li>
 * </ol>
 */
public final class EventChannel {

    private static final Logger log = LoggerFactory.getLogger(EventChannel.class);

    private final Map<String, AtomicLong> seqBySession = new ConcurrentHashMap<>();
    private final Map<String, List<Consumer<SequencedEvent>>> subscribersBySession = new ConcurrentHashMap<>();
    private final RolloutStore rolloutStore; // 可为 null（纯内存场景/单测）

    public EventChannel(RolloutStore rolloutStore) {
        this.rolloutStore = rolloutStore;
    }

    public Subscription subscribe(String sessionId, Consumer<SequencedEvent> consumer) {
        var list = subscribersBySession.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>());
        list.add(consumer);
        return () -> list.remove(consumer);
    }

    /** 分配序号 → 持久化（尽力而为）→ 扇出（隔离）。 */
    public void dispatch(String sessionId, AgentEvent event) {
        long seq = seqBySession
                .computeIfAbsent(sessionId, k -> new AtomicLong(0))
                .incrementAndGet();
        var sequenced = new SequencedEvent(seq, java.time.Instant.now(), event);

        if (rolloutStore != null) {
            try {
                rolloutStore.append(sessionId, sequenced);
            } catch (RuntimeException persistFailed) {
                // 持久化失败不能阻断对话：记日志继续扇出（降级为仅在线可见）
                log.error("[channel] rollout append failed for session {}", sessionId, persistFailed);
            }
        }
        for (var sub : subscribersBySession.getOrDefault(sessionId, List.of())) {
            try {
                sub.accept(sequenced);
            } catch (RuntimeException subscriberBroken) {
                log.warn("[channel] subscriber error isolated", subscriberBroken);
            }
        }
    }

    /** 当前会话已派发的最大 seq（运维与续传判断用）。 */
    public long currentSeq(String sessionId) {
        return seqBySession.getOrDefault(sessionId, new AtomicLong(0)).get();
    }

    /**
     * 播种序号（进程重启后首次触达该会话时调用）：内存计数器为 0 且持久化已有历史时，
     * 从持久化最大 seq 续起——否则 seq 从 1 重来，与库里旧行主键冲突导致新事件被静默丢弃
     * （历史表现为"事件回放缺失、轮次错乱"）；turn_seq 同源，一并修正。
     * 计数器已初始化（本进程已派发过事件）时不做任何改动。
     */
    public long ensureSeq(String sessionId, java.util.function.LongSupplier persistedTail) {
        var counter = seqBySession.computeIfAbsent(sessionId, k -> new AtomicLong(0));
        if (counter.get() == 0) {
            long tail;
            try {
                tail = persistedTail.getAsLong();
            } catch (RuntimeException e) {
                log.warn("[channel] 会话 {} 读取持久化 seq 失败，按 0 续起: {}", sessionId, e.toString());
                return 0;
            }
            if (tail > 0) {
                counter.set(tail);
                log.info("[channel] 会话 {} 事件序号从持久化续起: {}", sessionId, tail);
            }
        }
        return counter.get();
    }

    /** 测试与重启恢复场景使用：把计数器拨到指定位置之后。 */
    public void seedSeq(String sessionId, long lastKnownSeq) {
        seqBySession.computeIfAbsent(sessionId, k -> new AtomicLong(0)).set(lastKnownSeq);
    }

    @FunctionalInterface
    public interface Subscription extends AutoCloseable {
        void close();
    }
}
