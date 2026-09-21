package com.hiox.server.service.kb.impl;

import com.hiox.common.Ids;
import com.hiox.common.Json;
import com.hiox.common.util.Digests;
import com.hiox.rag.ChunkStore;
import com.hiox.rag.IngestService;
import com.hiox.rag.SliceMode;
import com.hiox.storage.mysql.entity.KbDocumentEntity;
import com.hiox.storage.mysql.mapper.KbDocumentMapper;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.api.vo.KbStatsVO;
import com.hiox.server.api.vo.KbUploadVO;
import com.hiox.server.service.kb.KbDocumentAdminService;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import com.hiox.storage.oss.ObjectStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 知识库文档运营服务实现。
 * 内容寻址去重：docId = sha256，同内容重传 = 元数据覆盖 + version+1 + 重新切片。
 */
@Service
public class KbDocumentAdminServiceImpl implements KbDocumentAdminService {

    private static final Logger log = LoggerFactory.getLogger(KbDocumentAdminServiceImpl.class);

    private final ChunkStore kbChunks;
    private final IngestService ingest;
    private final ObjectStorage storage;
    private final ConsoleQueryMapper consoleQuery;
    private final KbDocumentMapper kbDocuments;
    private final com.hiox.server.service.graph.GraphWikiPurgeService purgeService;

    public KbDocumentAdminServiceImpl(ChunkStore kbChunks, IngestService ingest,
                                      ObjectStorage storage, ConsoleQueryMapper consoleQuery,
                                      KbDocumentMapper kbDocuments,
                                      com.hiox.server.service.graph.GraphWikiPurgeService purgeService) {
        this.kbChunks = kbChunks;
        this.ingest = ingest;
        this.storage = storage;
        this.consoleQuery = consoleQuery;
        this.kbDocuments = kbDocuments;
        this.purgeService = purgeService;
    }

    /**
     * 上传与摄取分离：上传只做内容寻址去重 + OSS 归档 + 建 PENDING 任务行，
     * 切片/向量化由后台摄取 Worker 异步执行（失败自动重试 ≤3 次）。
     */
    @Override
    public KbUploadVO upload(String fileName, byte[] data, String contentType,
                             String title, String libraryId, String sliceMode, String sliceConfig) {
        String name = fileName == null || fileName.isBlank() ? "upload.bin" : fileName;
        String sha256 = Digests.sha256Hex(data);
        // 内容寻址去重：同 sha256 复用原 docId（元数据覆盖 + version+1 + 重新摄取）；新内容发短 ID
        KbDocumentEntity existing = kbDocuments.selectBySha256(sha256);
        String finalDocId = existing != null ? existing.getDocId() : Ids.id("doc");
        String baseName = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name;
        String finalTitle = title == null || title.isBlank() ? baseName : title.trim();
        String fileType = name.contains(".")
                ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "";
        String finalMime = contentType == null || contentType.isBlank()
                ? "application/octet-stream" : contentType;

        // 切片策略：文档显式指定 > 库默认 > AUTO
        SliceMode mode = SliceMode.of(sliceMode);
        Map<String, Object> cfg = parseConfig(sliceConfig);
        if (mode == SliceMode.AUTO && libraryId != null && !libraryId.isBlank()) {
            try {
                var lib = consoleQuery.selectLibrary(libraryId);
                if (lib != null && lib.sliceMode() != null) {
                    mode = SliceMode.of(lib.sliceMode());
                    String libCfg = lib.sliceConfig() == null ? "" : lib.sliceConfig();
                    if (!libCfg.isBlank() && cfg.isEmpty()) {
                        cfg = parseConfig(libCfg);
                    }
                }
            } catch (Exception ignoreLibLookup) {
                // 库默认策略读取失败按 AUTO
            }
        }

        // 原文件归档对象存储（Worker 回源取字节）；归档失败即任务无法处理，直接报错
        String ossKey;
        try {
            ossKey = storage.put("kb/" + finalDocId + "/" + name, data, finalMime);
        } catch (RuntimeException archiveFailed) {
            log.error("[kb-upload] OSS 归档失败，文档 {} 未建任务: {}", finalDocId, archiveFailed.toString());
            throw new ConsoleException("对象存储暂不可用，请稍后重试", 500);
        }

        // 建任务行：PENDING，重试清零；重传期间保留旧 chunk_count（新切片完成前旧内容仍可检索）
        KbDocumentEntity row = new KbDocumentEntity();
        row.setDocId(finalDocId);
        row.setLibraryId(libraryId == null ? "" : libraryId);
        row.setFileName(name);
        row.setTitle(finalTitle);
        row.setFileType(fileType);
        row.setMime(finalMime);
        row.setFileSize((long) data.length);
        row.setSha256(sha256);
        row.setVersion(existing != null && existing.getVersion() != null ? existing.getVersion() + 1 : 1);
        row.setChunkCount(existing != null && existing.getChunkCount() != null ? existing.getChunkCount() : 0);
        row.setStatus("PENDING");
        row.setRetryCount(0);
        row.setLastError("");
        kbDocuments.upsert(row);
        // oss_key/mime 回写：Worker 从 OSS 回源字节执行切片向量化
        kbDocuments.updateArchiveMeta(finalDocId, finalMime, ossKey);
        // 挂载到知识库 + 记录文档级切片策略（文档设置弹窗可改后重传生效）
        try {
            consoleQuery.attachDocument(finalDocId, libraryId == null ? "" : libraryId,
                    mode.name(), Json.toJson(cfg));
        } catch (Exception ignoreAttach) {
            // 挂库失败不影响任务
        }

        return new KbUploadVO(finalDocId, finalTitle, row.getChunkCount(), mode.name(), ossKey, "PENDING");
    }

    @Override
    public KbStatsVO stats() {
        var counts = new java.util.LinkedHashMap<String, Integer>();
        kbChunks.all().forEach(c -> counts.merge(c.docId(), 1, Integer::sum));
        var documents = counts.entrySet().stream()
                .map(e -> new KbStatsVO.DocChunkCount(e.getKey(), e.getValue()))
                .toList();
        return new KbStatsVO(kbChunks.count(), documents);
    }

    @Override
    public void delete(String docId) {
        // 判定依据 = kb_document 行是否存在过（chunk 数对无归档文档恒为 0，不可作依据）
        KbDocumentEntity row = kbDocuments.selectById(docId);
        boolean existed = row != null || kbChunks.titleOf(docId).isPresent();
        // 先清派生数据（图谱贡献 + wiki 页/向量，需在 chunk 级联删除前取 chunk id）
        if (existed) {
            purgeService.purgeDoc(row == null ? "" : row.getLibraryId(), docId);
        }
        kbChunks.remove(docId);
        if (!existed) {
            throw ConsoleException.notFound("文档");
        }
    }

    // ---------------- internals ----------------

    private static Map<String, Object> parseConfig(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return Json.MAPPER.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception ignoreBadJson) {
            return Map.of(); // 策略参数解析失败按默认处理
        }
    }
}
