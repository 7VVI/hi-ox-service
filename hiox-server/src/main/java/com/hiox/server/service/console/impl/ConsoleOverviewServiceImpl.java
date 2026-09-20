package com.hiox.server.service.console.impl;

import com.hiox.rag.ChunkStore;
import com.hiox.storage.mysql.vo.ConsoleOverviewVO;
import com.hiox.storage.mysql.vo.SessionTrendVO;
import com.hiox.server.service.console.ConsoleOverviewService;
import com.hiox.server.service.stats.ActiveSessionStatsService;
import com.hiox.storage.vector.VectorFaqStore;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 概览服务实现：聚合三个依赖的规模指标。
 * 任一依赖不可用只降级对应字段（-1/false），不抛错——概览是纯只读展示。
 */
@Service
public class ConsoleOverviewServiceImpl implements ConsoleOverviewService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleOverviewServiceImpl.class);

    private final ConsoleQueryMapper consoleQuery;
    private final VectorFaqStore faqStore;
    private final ChunkStore kbChunks;
    private final ActiveSessionStatsService activeStats;

    public ConsoleOverviewServiceImpl(ConsoleQueryMapper consoleQuery, VectorFaqStore faqStore,
                                      ChunkStore kbChunks, ActiveSessionStatsService activeStats) {
        this.consoleQuery = consoleQuery;
        this.faqStore = faqStore;
        this.kbChunks = kbChunks;
        this.activeStats = activeStats;
    }

    @Override
    public ConsoleOverviewVO overview() {
        int conversations;
        try {
            conversations = (int) consoleQuery.countConversations("", "", "");
        } catch (Exception dbDown) {
            log.warn("[console] MySQL 不可用: {}", dbDown.toString());
            conversations = -1;
        }
        long faqCount = faqStore.available() ? faqStore.count() : -1;
        Set<String> docs = new LinkedHashSet<>();
        kbChunks.all().forEach(c -> docs.add(c.docId()));
        return new ConsoleOverviewVO(
                conversations, faqStore.available(), faqCount, kbChunks.count(), docs.size(),
                faqStore.type());
    }

    @Override
    public List<SessionTrendVO> sessionTrend(int days) {
        int n = Math.min(Math.max(days, 1), 60);
        LocalDate today = LocalDate.now();
        List<String> dayKeys = new ArrayList<>(n);
        for (int i = n - 1; i >= 0; i--) {
            dayKeys.add(today.minusDays(i).toString());
        }

        Map<String, Long> created = new HashMap<>();
        try {
            for (SessionTrendVO r : consoleQuery.selectSessionCreatedTrend(n)) {
                if (r != null && r.day() != null && r.sessions() != null) {
                    created.put(r.day(), r.sessions());
                }
            }
        } catch (Exception dbDown) {
            log.warn("[console] 会话趋势 MySQL 不可用", dbDown);
        }
        Map<String, Long> activeDb = new HashMap<>();
        try {
            for (SessionTrendVO r : consoleQuery.selectDailyActiveStats(n)) {
                if (r != null && r.day() != null && r.activeSessions() != null) {
                    activeDb.put(r.day(), r.activeSessions());
                }
            }
        } catch (Exception dbDown) {
            log.warn("[console] 活跃会话落盘历史不可用: {}", dbDown.toString());
        }

        List<SessionTrendVO> out = new ArrayList<>(n);
        for (String day : dayKeys) {
            // Redis 实时值与落盘历史取大：落盘前今日数不含最新打点，Redis 键丢失时仍保有落盘历史
            long active = Math.max(activeDb.getOrDefault(day, 0L),
                    activeStats.liveActiveCount(LocalDate.parse(day)));
            out.add(new SessionTrendVO(day, created.getOrDefault(day, 0L), active));
        }
        return out;
    }
}
