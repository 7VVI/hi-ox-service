package com.hiox.server.service.stats;

import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;

/**
 * 活跃会话统计：Redis 按日集合实时计数 + 定时落盘 MySQL（ops_stat_daily）。
 *
 * <p>打点：用户发消息时 SADD 会话 ID 到 hiox:stats:active:{yyyyMMdd}，当日去重；
 * 落盘：定时任务对今天/昨天两个键 SCARD 后 upsert 进 MySQL（昨天兜底跨零点尾部数据）；
 * 读取：趋势接口用「DB 落盘历史 ∪ Redis 实时值」取大，Redis 丢失/未启用时仍有落盘历史。
 * 任一依赖不可用只静默降级（告警限频），绝不阻塞聊天主链路。</p>
 */
@Service
public class ActiveSessionStatsService {

    private static final Logger log = LoggerFactory.getLogger(ActiveSessionStatsService.class);
    private static final DateTimeFormatter DAY_KEY = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** 集合保留时长：覆盖 14 天趋势窗口还有富余；落盘后的历史不依赖键存活。 */
    private static final Duration RETAIN = Duration.ofDays(16);
    /** 告警限频：同因故障每分钟最多刷一条 WARN。 */
    private static final long WARN_INTERVAL_MS = 60_000;

    private final StringRedisTemplate redis;
    private final ConsoleQueryMapper consoleQuery;
    private final boolean enabled;
    private final String keyPrefix;

    private final AtomicLong lastWarnAt = new AtomicLong();
    /** 打点专用单线程执行器（有界队列+丢弃策略）：Redis 故障时快速失败并丢弃打点，不反压聊天线程。 */
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            1, 1, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(10_000),
            r -> {
                var t = new Thread(r, "stats-active");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardPolicy());

    public ActiveSessionStatsService(StringRedisTemplate redis,
                                     ConsoleQueryMapper consoleQuery,
                                     @Value("${hiox.stats.active.enabled:true}") boolean enabled,
                                     @Value("${hiox.stats.active.key-prefix:hiox:stats:active:}") String keyPrefix) {
        this.redis = redis;
        this.consoleQuery = consoleQuery;
        this.enabled = enabled;
        this.keyPrefix = keyPrefix;
    }

    /** 会话产生互动（用户发消息）时打点：异步 SADD，重复成员自然去重；失败静默。 */
    public void record(String conversationId) {
        if (!enabled) return;
        executor.execute(() -> {
            try {
                String key = keyPrefix + LocalDate.now().format(DAY_KEY);
                Long added = redis.opsForSet().add(key, conversationId);
                if (added != null && added > 0) {
                    redis.expire(key, RETAIN);
                }
            } catch (Exception e) {
                warnThrottled("record", e);
            }
        });
    }

    /** 定时落盘：今天 + 昨天（跨零点兜底）；键不存在（过期/未启用/Redis 清空）则跳过，不清零历史。 */
    @Scheduled(fixedDelayString = "${hiox.stats.active.flush-interval-ms:60000}", initialDelay = 20_000)
    public void flushToDatabase() {
        if (!enabled) return;
        for (int ago = 0; ago <= 1; ago++) {
            LocalDate day = LocalDate.now().minusDays(ago);
            try {
                String key = keyPrefix + day.format(DAY_KEY);
                if (!Boolean.TRUE.equals(redis.hasKey(key))) continue;
                Long size = redis.opsForSet().size(key);
                if (size == null) continue;
                consoleQuery.upsertDailyActiveStat(day.toString(), size.intValue());
            } catch (Exception e) {
                warnThrottled("flush " + day, e);
            }
        }
    }

    /** 某日实时活跃数（趋势合并用）；Redis 不可用/未启用返回 0，由服务层与落盘历史取大。 */
    public long liveActiveCount(LocalDate day) {
        if (!enabled) return 0;
        try {
            Long size = redis.opsForSet().size(keyPrefix + day.format(DAY_KEY));
            return size == null ? 0 : size;
        } catch (Exception e) {
            return 0;
        }
    }

    private void warnThrottled(String action, Exception e) {
        long now = System.currentTimeMillis();
        long last = lastWarnAt.get();
        if (now - last >= WARN_INTERVAL_MS && lastWarnAt.compareAndSet(last, now)) {
            log.warn("[stats] 活跃会话 Redis {} 失败（限频告警，恢复后自动继续）: {}", action, e.toString());
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
