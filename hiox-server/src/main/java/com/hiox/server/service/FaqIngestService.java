package com.hiox.server.service;

import com.hiox.rag.faq.FaqEntry;
import com.hiox.rag.faq.FaqFieldExtractor;
import com.hiox.rag.faq.FaqParsers;
import com.hiox.rag.parse.TikaDocumentParser;
import com.hiox.storage.milvus.MilvusFaqStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * FAQ 知识库灌库服务：扫描 docs 目录下的 FAQ 文档 → Tika 解析 → 问答对切分 →
 * 结构化抽取/去重 → 灌入 Milvus（按 source 幂等，重灌不产生脏数据）。
 *
 * <p>启动时自动执行一次（异步，不阻塞应用启动）；也可通过
 * POST /admin/faq/reingest 手动触发。</p>
 */
@Service
public class FaqIngestService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(FaqIngestService.class);

    private final MilvusFaqStore store;
    private final Path docsDir;
    private final boolean autoIngest;
    private final TikaDocumentParser tika = new TikaDocumentParser();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "faq-ingest");
        t.setDaemon(true);
        return t;
    });

    public FaqIngestService(MilvusFaqStore store, String docsDir, boolean autoIngest) {
        this.store = store;
        this.docsDir = Path.of(docsDir == null ? "" : docsDir);
        this.autoIngest = autoIngest;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (autoIngest) {
            ingestAllAsync();
        }
    }

    /** 启动/手动触发：异步灌库，立即返回已提交任务。 */
    public CompletableFuture<Map<String, Integer>> ingestAllAsync() {
        return CompletableFuture.supplyAsync(this::ingestAll, executor);
    }

    /**
     * 同步灌库：扫描 docs 目录全部 .docx，逐文档解析/抽取/去重/写入。
     *
     * @return 文件名 → 入库条数
     */
    public Map<String, Integer> ingestAll() {
        var counts = new LinkedHashMap<String, Integer>();
        if (!store.available()) {
            log.warn("[faq-ingest] Milvus 或 Embedding 未配置，跳过 FAQ 灌库");
            return counts;
        }
        if (!Files.isDirectory(docsDir)) {
            log.warn("[faq-ingest] 文档目录不存在: {}", docsDir.toAbsolutePath());
            return counts;
        }
        store.ensureCollection();
        try (var files = Files.list(docsDir)) {
            files.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".docx"))
                    .sorted()
                    .forEach(p -> {
                        String filename = p.getFileName().toString();
                        try {
                            int n = ingestDoc(p);
                            counts.put(filename, n);
                        } catch (Exception e) {
                            log.error("[faq-ingest] {} 灌库失败", filename, e);
                            counts.put(filename, -1);
                        }
                    });
        } catch (Exception e) {
            log.error("[faq-ingest] 扫描文档目录失败: {}", e.toString());
        }
        // 全部文档灌完后最多 flush 一次（尽力而为；服务端对 flush 限流 0.1/s，
        // 失败只告警——Milvus 后台自动 flush，数据照常可检索）
        store.flushBestEffort();
        log.info("[faq-ingest] 完成，共 {} 个文档: {}", counts.size(), counts);
        return counts;
    }

    /** 单文档：Tika 解析 → 问答对切分 → 结构化抽取/去重 → Milvus 幂等写入。 */
    private int ingestDoc(Path docx) throws Exception {
        String filename = docx.getFileName().toString();
        byte[] data = Files.readAllBytes(docx);
        return ingestFile(filename, data);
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