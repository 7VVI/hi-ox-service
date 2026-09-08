package com.hiox.server.service.console.impl;

import com.hiox.rag.ChunkStore;
import com.hiox.storage.mysql.vo.ConsoleOverviewVO;
import com.hiox.server.service.console.ConsoleOverviewService;
import com.hiox.storage.milvus.MilvusFaqStore;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 概览服务实现：聚合三个依赖的规模指标。
 * 任一依赖不可用只降级对应字段（-1/false），不抛错——概览是纯只读展示。
 */
@Service
public class ConsoleOverviewServiceImpl implements ConsoleOverviewService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleOverviewServiceImpl.class);

    private final ConsoleQueryMapper consoleQuery;
    private final MilvusFaqStore faqStore;
    private final ChunkStore kbChunks;

    public ConsoleOverviewServiceImpl(ConsoleQueryMapper consoleQuery, MilvusFaqStore faqStore,
                                      ChunkStore kbChunks) {
        this.consoleQuery = consoleQuery;
        this.faqStore = faqStore;
        this.kbChunks = kbChunks;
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
                conversations, faqStore.available(), faqCount, kbChunks.count(), docs.size());
    }
}
