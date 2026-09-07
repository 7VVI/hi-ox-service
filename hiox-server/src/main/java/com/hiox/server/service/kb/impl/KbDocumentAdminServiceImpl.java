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

import java.util.LinkedHashMap;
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

    public KbDocumentAdminServiceImpl(ChunkStore kbChunks, IngestService ingest,
                                      ObjectStorage storage, ConsoleQueryMapper consoleQuery,
                                      KbDocumentMapper kbDocuments) {
        this.kbChunks = kbChunks;
        this.ingest = ingest;
        this.storage = storage;
        this.consoleQuery = consoleQuery;
        this.kbDocuments = kbDocuments;
    }

    @Override
    public KbUploadVO upload(String fileName, byte[] data, String contentType,
                             String title, String libraryId, String sliceMode, String sliceConfig) {
        String name = fileName == null || fileName.isBlank() ? "upload.bin" : fileName;
        String sha256 = Digests.sha256Hex(data);
        // 内容寻址去重：同 sha256 复用原 docId（元数据覆盖 + version+1 + 重新切片）；新内容发短 ID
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

        // 摄取（全元信息随文档行落库：sha256 为去重键，docId 为短 ID）
        int chunks = ingest.ingestBinary(finalDocId, finalTitle, data, name,
                finalMime, mode, cfg,
                new ChunkStore.FileInfo(name, finalTitle, fileType, finalMime, data.length, sha256));

        // 挂载到知识库 + 记录文档级切片策略（文档设置弹窗可改后重传生效）
        try {
            consoleQuery.attachDocument(finalDocId, libraryId == null ? "" : libraryId,
                    mode.name(), Json.toJson(cfg));
        } catch (Exception ignoreAttach) {
            // 挂库失败不影响入库
        }

        // 原文件归档对象存储（kb/{docId}/{filename}），oss_key/mime 回写供后台在线预览
        String ossKey = null;
        try {
            ossKey = storage.put("kb/" + finalDocId + "/" + name, data, finalMime);
            kbChunks.updateArchiveMeta(finalDocId, finalMime, ossKey);
        } catch (RuntimeException archiveFailed) {
            // 归档失败不阻塞文本入库（知识检索只依赖 chunk），仅预览不可用
        }

        return new KbUploadVO(finalDocId, finalTitle, chunks, mode.name(), ossKey);
    }

    @Override
    public KbStatsVO stats() {
        var docs = new LinkedHashMap<String, Integer>();
        kbChunks.all().forEach(c -> docs.merge(c.docId(), 1, Integer::sum));
        return new KbStatsVO(kbChunks.count(), docs);
    }

    @Override
    public void delete(String docId) {
        // 判定依据 = kb_document 行是否存在过（chunk 数对无归档文档恒为 0，不可作依据）
        boolean existed = kbChunks.titleOf(docId).isPresent();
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
