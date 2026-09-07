package com.hiox.storage.mysql.leaf;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Leaf 号段发号器（美团 Leaf segment 模式的轻量实现）：
 * 每个 biz_tag 维护内存号段 [current, current+step)，耗尽时在 DB 行上
 * {@code UPDATE leaf_alloc SET max_id = max_id + step} 抢占下一段（行锁保证多副本不重号）。
 *
 * <p>业务主键一律经本器生成，替代数据库自增：分库分表/迁库不冲突，ID 趋势递增对索引友好。
 * Bean 装配在 server 模块 HarnessConfig（本模块不依赖 Spring）。</p>
 */
public class LeafIdGenerator {

    private static final Logger log = LoggerFactory.getLogger(LeafIdGenerator.class);

    private final DataSource dataSource;
    private final int defaultStep;
    private final Map<String, Segment> segments = new ConcurrentHashMap<>();

    public LeafIdGenerator(DataSource dataSource, int defaultStep) {
        this.dataSource = dataSource;
        this.defaultStep = Math.max(1, defaultStep);
    }

    /**
     * 取下一个 ID。biz_tag 首次使用时在 leaf_alloc 自动登记（INSERT IGNORE）。
     *
     * @throws IllegalStateException 号段抢占连续失败（数据库不可用）
     */
    public long nextId(String bizTag) {
        return segments.computeIfAbsent(bizTag, k -> new Segment(defaultStep))
                .next(this, bizTag);
    }

    private static final class Segment {

        private final AtomicLong cursor = new AtomicLong(0);
        private volatile long segmentEnd = -1;
        private final int step;

        Segment(int step) {
            this.step = step;
        }

        long next(LeafIdGenerator generator, String bizTag) {
            while (true) {
                long next = cursor.incrementAndGet();
                if (next <= segmentEnd) {
                    return next;
                }
                // 号段耗尽：抢占新段（双检，并发下只有一个请求真正打 DB）
                synchronized (this) {
                    if (cursor.get() > segmentEnd) {
                        long newEnd = generator.fetchAndAdvance(bizTag, step);
                        cursor.set(newEnd - step);
                        segmentEnd = newEnd;
                        log.debug("[leaf] {} 新号段 [{}, {}]", bizTag, newEnd - step + 1, newEnd);
                    }
                }
            }
        }
    }

    /** DB 行上原子抢占 [maxId+1, maxId+step]；行不存在时先登记（初始 max_id=0）。 */
    private long fetchAndAdvance(String bizTag, int step) {
        ensureRow(bizTag);
        String update = "UPDATE leaf_alloc SET max_id = LAST_INSERT_ID(max_id + ?) WHERE biz_tag = ?";
        String select = "SELECT LAST_INSERT_ID()";
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(update)) {
                ps.setInt(1, step);
                ps.setString(2, bizTag);
                ps.executeUpdate();
                try (PreparedStatement sel = c.prepareStatement(select);
                     ResultSet rs = sel.executeQuery()) {
                    rs.next();
                    long newEnd = rs.getLong(1);
                    c.commit();
                    return newEnd;
                } catch (Exception e) {
                    c.rollback();
                    throw e;
                }
            } finally {
                c.setAutoCommit(true);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Leaf 号段抢占失败（biz_tag=" + bizTag + "）", e);
        }
    }

    /** 首次使用的 biz_tag 自动登记（INSERT IGNORE，step 用默认步长）。 */
    private void ensureRow(String bizTag) {
        String insert = "INSERT IGNORE INTO leaf_alloc(biz_tag, max_id, step, description) "
                + "VALUES (?, 0, ?, 'auto-registered')";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(insert)) {
            ps.setString(1, bizTag);
            ps.setInt(2, defaultStep);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new IllegalStateException("Leaf 号段登记失败（biz_tag=" + bizTag + "）", e);
        }
    }
}
