package com.hiox.server.service.impl;

import com.hiox.rag.faq.FaqEntry;
import com.hiox.rag.faq.FaqFieldExtractor;
import com.hiox.rag.faq.FaqParsers;
import com.hiox.rag.parse.TikaDocumentParser;
import com.hiox.server.service.FaqIngestService;
import com.hiox.storage.milvus.MilvusFaqStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * FAQ 导入服务实现。
 */
@Service
public class FaqIngestServiceImpl implements FaqIngestService {

    private final MilvusFaqStore store;
    private final TikaDocumentParser tika = new TikaDocumentParser();

    public FaqIngestServiceImpl(MilvusFaqStore store) {
        this.store = store;
    }

    @Override
    public int ingestFile(String fileName, byte[] data) throws Exception {
        String name = fileName == null || fileName.isBlank() ? "import.txt" : fileName;
        if (!store.available()) {
            throw new IllegalStateException("Milvus 或 Embedding 未配置，FAQ 功能不可用");
        }
        store.ensureCollection();
        String text = tika.parse(data, name, null);
        List<FaqEntry> entries = new ArrayList<>(FaqParsers.parse(name, text));
        entries.forEach(FaqFieldExtractor::enrich);
        String source = name.contains(".")
                ? name.replaceAll("(?i)\\.[^.]+$", "") : name;
        entries.forEach(e -> e.setSource(source));
        FaqParsers.dedup(entries);
        entries.forEach(e -> {
            if (e.getAnswer() == null || e.getAnswer().isBlank()) {
                e.setAnswer("（原文档未提供解答，请联系服务热线确认。）");
            }
        });
        int n = store.ingest(source, entries);
        FaqParsers.logCounts(source, n);
        store.flushBestEffort();
        return n;
    }
}
