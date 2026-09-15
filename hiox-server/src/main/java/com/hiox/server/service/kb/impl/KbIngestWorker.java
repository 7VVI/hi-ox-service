package com.hiox.server.service.kb.impl;

import com.hiox.common.Json;
import com.hiox.rag.ChunkStore;
import com.hiox.rag.IngestService;
import com.hiox.rag.SliceMode;
import com.hiox.storage.mysql.entity.KbDocumentEntity;
import com.hiox.storage.mysql.mapper.KbDocumentMapper;
import com.hiox.storage.oss.ObjectStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PostConstruct;

/**
 * 知识库摄取 Worker：与上传接口解耦的后台任务处理器。
 *
 * 上传接口只建 PENDING 任务行（原文件已归档 OSS）；本 Worker 轮询认领，
 * 从 OSS 回源字节后执行切片 + 向量化，成功置 READY，失败自动重试（≤3 次）。
 * 单实例内 AtomicBoolean 防重入；多副本部署时 PROCESSING 行可借启动恢复兜底。
 */
@Component
public class KbIngestWorker {

    private static final Logger log = LoggerFactory.getLogger(KbIngestWorker.class);
    /** 失败自动重试上限；达到后置 FAILED（重新上传同内容可重置）。 */
    private static final int MAX_RETRIES = 3;

    private final KbDocumentMapper kbDocuments;
    private final IngestService ingest;
    private final ObjectStorage storage;
    private final com.hiox.storage.mysql.mapper.ConsoleQueryMapper consoleQuery;
    private final com.hiox.server.model.EmbeddingManager embeddingManager;
    private final javax.sql.DataSource dataSource;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public KbIngestWorker(KbDocumentMapper kbDocuments, IngestService ingest, ObjectStorage storage,
                          com.hiox.storage.mysql.mapper.ConsoleQueryMapper consoleQuery,
                          com.hiox.server.model.EmbeddingManager embeddingManager,
                          javax.sql.DataSource dataSource) {
        this.kbDocuments = kbDocuments;
        this.ingest = ingest;
        this.storage = storage;
        this.consoleQuery = consoleQuery;
        this.embeddingManager = embeddingManager;
        this.dataSource = dataSource;
    }

    /** 启动迁移：存量库补任务态列（列已存在时静默），随后恢复中断任务。 */
    @PostConstruct
    void migrateAndRecover() {
        String[][] columns = {
                {"retry_count", "INT NOT NULL DEFAULT 0"},
                {"last_error", "VARCHAR(512) NOT NULL DEFAULT ''"},
        };
        for (String[] col : columns) {
            try (var conn = dataSource.getConnection(); var st = conn.createStatement()) {
                st.execute("ALTER TABLE kb_document ADD COLUMN " + col[0] + " " + col[1]);
                log.info("[kb-ingest] 迁移：kb_document 增加列 {}", col[0]);
            } catch (Exception alreadyThere) {
                // 列已存在 / 表未建：静默
            }
        }
        try {
            int n = kbDocuments.resetProcessingToPending();
            if (n > 0) {
                log.info("[kb-ingest] 启动恢复：{} 个中断的摄取任务已放回队列", n);
            }
        } catch (Exception ignoreMigrating) {
            // 表结构未就绪等情况静默（列缺失时轮询同样安全跳过）
        }
    }

    @Scheduled(fixedDelay = 3000)
    public void tick() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            List<KbDocumentEntity> batch = kbDocuments.selectProcessable();
            for (KbDocumentEntity doc : batch) {
                process(doc);
            }
        } catch (Exception e) {
            // 无崩溃原则：单轮失败只记日志，下一轮继续
            log.warn("[kb-ingest] 轮询异常: {}", e.toString());
        } finally {
            running.set(false);
        }
    }

    private void process(KbDocumentEntity doc) {
        int attempted = doc.getRetryCount() == null ? 0 : doc.getRetryCount();
        kbDocuments.updateTaskState(doc.getDocId(), "PROCESSING", attempted, "", keptChunks(doc));
        try {
            byte[] data = doc.getOssKey() == null ? null : storage.get(doc.getOssKey());
            if (data == null || data.length == 0) {
                throw new IllegalStateException("OSS 原文件缺失: " + doc.getOssKey());
            }
            SliceMode mode = SliceMode.of(doc.getSliceMode());
            Map<String, Object> cfg = parseConfig(doc.getSliceConfig());
            // 按知识库配置的向量模型做向量化（库未配置时回退默认模型）
            String embedModel = libraryEmbedModel(doc.getLibraryId());
            int chunks = ingest.ingestBinary(doc.getDocId(), doc.getTitle(), data, doc.getFileName(),
                    doc.getMime(), mode, cfg,
                    new ChunkStore.FileInfo(doc.getFileName(), doc.getTitle(), doc.getFileType(),
                            doc.getMime(), data.length, doc.getSha256()),
                    embeddingManager.forName(embedModel));
            kbDocuments.updateTaskState(doc.getDocId(), "READY", 0, "", chunks);
            // ingestBinary 内部 upsert 会把 library_id 置空，完成后按任务行重新挂库
            reattach(doc);
            // 库开启图谱/Wiki 时入队派生任务（首次摄取与重传覆盖都会走到这里）；
            // 入队失败不影响摄取结果，可在后台手动重建
            enqueueDerivedTasks(doc);
            log.info("[kb-ingest] {} 摄取完成，{} 切片", doc.getDocId(), chunks);
        } catch (Exception e) {
            int retry = attempted + 1;
            boolean giveUp = retry >= MAX_RETRIES;
            String status = giveUp ? "FAILED" : "PENDING";
            kbDocuments.updateTaskState(doc.getDocId(), status, retry, trim(e.toString()), keptChunks(doc));
            reattach(doc);
            log.warn("[kb-ingest] {} 第 {} 次摄取失败{}: {}", doc.getDocId(), retry,
                    giveUp ? "（已达上限，置 FAILED）" : "（将自动重试）", e.toString());
        }
    }

    /** 文档所属知识库的向量模型名（库未配置/查询失败返回空串 = 默认模型）。 */
    private String libraryEmbedModel(String libraryId) {
        if (libraryId == null || libraryId.isBlank()) {
            return "";
        }
        try {
            var lib = consoleQuery.selectLibrary(libraryId);
            return lib == null || lib.embedModel() == null ? "" : lib.embedModel().trim();
        } catch (Exception e) {
            return "";
        }
    }

    /** ingest 内部 upsert 会清掉 library_id，处理完成后按任务行回填挂库关系。 */
    private void reattach(KbDocumentEntity doc) {
        try {
            if (doc.getLibraryId() != null && !doc.getLibraryId().isBlank()) {
                consoleQuery.attachDocument(doc.getDocId(), doc.getLibraryId(),
                        doc.getSliceMode() == null ? SliceMode.AUTO.name() : doc.getSliceMode(),
                        doc.getSliceConfig() == null || doc.getSliceConfig().isBlank()
                                ? "{}" : doc.getSliceConfig());
            }
        } catch (Exception ignoreAttach) {
            // 挂库失败不影响摄取结果，可在列表中手动重传修复
        }
    }

    /** 库开启图谱/Wiki 时按开关重置派生任务队列（retry 与错误清零，由各自 Worker 接管）。 */
    private void enqueueDerivedTasks(KbDocumentEntity doc) {
        if (doc.getLibraryId() == null || doc.getLibraryId().isBlank()) {
            return;
        }
        try {
            var lib = consoleQuery.selectLibrary(doc.getLibraryId());
            if (lib == null) {
                return;
            }
            if (lib.graphEnabled() == 1) {
                kbDocuments.resetGraphQueue(doc.getDocId());
            }
            if (lib.wikiEnabled() == 1) {
                kbDocuments.resetWikiQueue(doc.getDocId());
            }
        } catch (Exception ignoreEnqueue) {
            // 派生任务入队失败只告警：可在后台对库/文档手动重建
        }
    }

    /** 重试期间保留旧 chunk 计数（新切片完成前旧内容仍可检索）。 */
    private Integer keptChunks(KbDocumentEntity doc) {
        KbDocumentEntity fresh = kbDocuments.selectById(doc.getDocId());
        return fresh != null && fresh.getChunkCount() != null ? fresh.getChunkCount() : 0;
    }

    private static String trim(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 500 ? s : s.substring(0, 500);
    }

    private static Map<String, Object> parseConfig(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return Json.MAPPER.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception ignoreBadJson) {
            return Map.of();
        }
    }
}
