package com.hiox.server.service;

import com.hiox.rag.faq.FaqEntry;
import com.hiox.rag.faq.FaqFieldExtractor;
import com.hiox.rag.faq.FaqParsers;
import com.hiox.rag.parse.TikaDocumentParser;
import com.hiox.storage.milvus.MilvusFaqStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * FAQ 导入服务：后台「问答管理」上传的 FAQ 文档 → Tika 解析 → 问答对切分 →
 * 结构化抽取/去重 → Milvus 幂等写入（按 source 覆盖，同名重导不产生脏数据）。
 * FAQ 只从这里进入系统（目录扫描灌库已移除）。
 */
@Service
public class FaqIngestService {

    private final MilvusFaqStore store;
    private final TikaDocumentParser tika = new TikaDocumentParser();

    public FaqIngestService(MilvusFaqStore store) {
        this.store = store;
    }

    /**
     * 导入单个 FAQ 文档（doc/docx/md/txt）：Tika 解析 → 问答对切分 → 去重 → Milvus 幂等写入。
     * source 取文件名去扩展名，同名重导 = 幂等覆盖。
     *
     * @return 入库条数
     */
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
