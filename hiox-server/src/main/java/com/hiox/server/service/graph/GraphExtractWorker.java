package com.hiox.server.service.graph;

import com.hiox.storage.mysql.entity.KbDocumentEntity;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import com.hiox.storage.mysql.mapper.KbDocumentMapper;
import com.hiox.storage.mysql.vo.KbLibraryVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 知识图谱抽取 Worker（与摄取 Worker 同骨架）：轮询 graph_status=PENDING 且库开启图谱的文档，
 * 逐文档执行「切片 → LLM 抽实体关系 → 写 Neo4j」，失败自动重试（≤3 次）。
 * 单实例内 AtomicBoolean 防重入；Neo4j 不可用时抽取抛异常走重试，不阻塞摄取主链路。
 */
@Component
public class GraphExtractWorker {

    private static final Logger log = LoggerFactory.getLogger(GraphExtractWorker.class);
    private static final int MAX_RETRIES = 3;

    private final KbDocumentMapper kbDocuments;
    private final ConsoleQueryMapper consoleQuery;
    private final GraphExtractService extractService;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public GraphExtractWorker(KbDocumentMapper kbDocuments, ConsoleQueryMapper consoleQuery,
                              GraphExtractService extractService) {
        this.kbDocuments = kbDocuments;
        this.consoleQuery = consoleQuery;
        this.extractService = extractService;
    }

    @Scheduled(fixedDelay = 5000)
    public void tick() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            List<KbDocumentEntity> batch = kbDocuments.selectGraphProcessable();
            for (KbDocumentEntity doc : batch) {
                process(doc);
            }
        } catch (Exception e) {
            // 无崩溃原则：单轮失败只记日志，下一轮继续
            log.warn("[graph-extract] 轮询异常: {}", e.toString());
        } finally {
            running.set(false);
        }
    }

    private void process(KbDocumentEntity doc) {
        int attempted = doc.getGraphRetryCount() == null ? 0 : doc.getGraphRetryCount();
        kbDocuments.updateGraphState(doc.getDocId(), "PROCESSING", attempted, "");
        try {
            // 库显式配置了本体才直接使用；未配置传 null → 抽取服务按文档内容自动识别内置模板
            Ontology ontology = loadConfiguredOntology(doc.getLibraryId());
            int triples = extractService.extractDocument(doc, ontology);
            kbDocuments.updateGraphState(doc.getDocId(), "READY", 0, "");
            log.info("[graph-extract] {} 图谱抽取完成（{} 三元组）", doc.getDocId(), triples);
        } catch (Exception e) {
            int retry = attempted + 1;
            boolean giveUp = retry >= MAX_RETRIES;
            kbDocuments.updateGraphState(doc.getDocId(), giveUp ? "FAILED" : "PENDING",
                    retry, trim(e.toString()));
            log.warn("[graph-extract] {} 第 {} 次抽取失败{}: {}", doc.getDocId(), retry,
                    giveUp ? "（已达上限，置 FAILED）" : "（将自动重试）", e.toString());
        }
    }

    /** 库级本体：已配置 → 解析结果；未配置（空/{}）→ null（由抽取服务自动识别模板）。 */
    private Ontology loadConfiguredOntology(String libraryId) {
        if (libraryId == null || libraryId.isBlank()) {
            return null;
        }
        try {
            KbLibraryVO lib = consoleQuery.selectLibrary(libraryId);
            if (lib == null || !Ontology.configured(lib.ontology())) {
                return null;
            }
            return Ontology.parse(lib.ontology());
        } catch (Exception e) {
            return null;
        }
    }

    private static String trim(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 500 ? s : s.substring(0, 500);
    }
}
