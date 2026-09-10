package com.hiox.server.service.console.impl;

import com.hiox.common.Json;
import com.hiox.rag.ChunkStore;
import com.hiox.rag.SliceMode;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.storage.mysql.vo.KbDocSliceReqVO;
import com.hiox.storage.mysql.vo.KbDocVO;
import com.hiox.storage.mysql.vo.KbLibraryVO;
import com.hiox.storage.mysql.vo.KbSliceSavedVO;
import com.hiox.server.service.console.ConsoleKbDocumentService;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import com.hiox.storage.oss.ObjectStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库文档服务实现：归档清单 / 切片策略 / 原文件预览回源。
 */
@Service
public class ConsoleKbDocumentServiceImpl implements ConsoleKbDocumentService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleKbDocumentServiceImpl.class);

    private final ConsoleQueryMapper consoleQuery;
    private final ChunkStore kbChunks;
    private final ObjectStorage storage;
    private final com.hiox.storage.mysql.mapper.KbDocumentMapper kbDocuments;

    public ConsoleKbDocumentServiceImpl(ConsoleQueryMapper consoleQuery, ChunkStore kbChunks,
                                        ObjectStorage storage, com.hiox.storage.mysql.mapper.KbDocumentMapper kbDocuments) {
        this.consoleQuery = consoleQuery;
        this.kbChunks = kbChunks;
        this.storage = storage;
        this.kbDocuments = kbDocuments;
    }

    @Override
    public List<KbDocVO> listArchived() {
        try {
            return consoleQuery.selectKbDocuments();
        } catch (Exception dbDown) {
            log.warn("[console] kb_document 查询不可用，降级 chunk 推导: {}", dbDown.toString());
            var counts = new LinkedHashMap<String, Integer>();
            kbChunks.all().forEach(c -> counts.merge(c.docId(), 1, Integer::sum));
            return counts.entrySet().stream()
                    .map(e -> new KbDocVO(e.getKey(), kbChunks.titleOf(e.getKey()).orElse(""),
                            null, null, null, null, e.getValue(), SliceMode.AUTO.name(),
                            "READY", 0, null))
                    .sorted((a, b) -> Integer.compare(b.chunks(), a.chunks()))
                    .toList();
        }
    }

    @Override
    public KbSliceSavedVO saveSliceConfig(String docId, KbDocSliceReqVO req) {
        String libraryId = nz(req.libraryId());
        SliceMode effective = resolveSliceMode(req.sliceMode(), libraryId);
        int updated;
        try {
            updated = consoleQuery.attachDocument(docId, libraryId, effective.name(),
                    Json.toJson(req.sliceConfig() == null ? Map.of() : req.sliceConfig()));
        } catch (Exception e) {
            throw new ConsoleException("切片策略保存失败：" + e.getMessage(), 500);
        }
        if (updated == 0) {
            throw ConsoleException.notFound("文档");
        }
        return new KbSliceSavedVO(effective.name());
    }

    @Override
    public ResponseEntity<byte[]> loadFile(String docId) {
        KbDocVO meta;
        try {
            meta = consoleQuery.selectKbArchiveMeta(docId);
        } catch (Exception dbDown) {
            meta = null;
        }
        if (meta == null || meta.ossKey() == null || meta.ossKey().isBlank()) {
            throw ConsoleException.notFound("原文件归档");
        }
        byte[] data;
        try {
            data = storage.get(meta.ossKey());
        } catch (Exception e) {
            log.warn("[console] 预览回源失败 {}: {}", docId, e.toString());
            throw ConsoleException.notFound("原文件归档");
        }
        String mime = meta.mime() == null || meta.mime().isBlank()
                ? MediaType.APPLICATION_OCTET_STREAM_VALUE : meta.mime();
        String name = meta.ossKey().substring(meta.ossKey().lastIndexOf('/') + 1);
        String encodedName = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, mime)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + encodedName)
                .header("X-File-Name", encodedName)
                .body(data);
    }

    @Override
    public void rename(String docId, String title) {
        String base = title == null ? "" : title.trim();
        if (base.isEmpty()) {
            throw new ConsoleException("文档名称必填", 400);
        }
        KbDocVO meta = consoleQuery.selectKbArchiveMeta(docId);
        if (meta == null) {
            throw ConsoleException.notFound("文档");
        }
        String oldName = meta.fileName() == null ? "" : meta.fileName();
        // 后缀保护：输入若带旧后缀先剥掉，新完整文件名 = 新名称 + 原后缀
        String ext = oldName.lastIndexOf('.') > 0
                ? oldName.substring(oldName.lastIndexOf('.')) : "";
        if (!ext.isEmpty() && base.endsWith(ext)) {
            base = base.substring(0, base.length() - ext.length()).trim();
        }
        if (base.isEmpty()) {
            throw new ConsoleException("文档名称必填", 400);
        }
        try {
            kbDocuments.renameDocument(docId, base, base + ext);
        } catch (Exception e) {
            throw new ConsoleException("重命名失败：" + e.getMessage(), 500);
        }
    }

    @Override
    public ResponseEntity<byte[]> download(String docId) {
        KbDocVO meta;
        try {
            meta = consoleQuery.selectKbArchiveMeta(docId);
        } catch (Exception dbDown) {
            meta = null;
        }
        if (meta == null || meta.ossKey() == null || meta.ossKey().isBlank()) {
            throw ConsoleException.notFound("原文件归档");
        }
        byte[] data;
        try {
            data = storage.get(meta.ossKey());
        } catch (Exception e) {
            log.warn("[console] 下载回源失败 {}: {}", docId, e.toString());
            throw ConsoleException.notFound("原文件归档");
        }
        String name = meta.ossKey().substring(meta.ossKey().lastIndexOf('/') + 1);
        String encodedName = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM_VALUE)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encodedName)
                .body(data);
    }

    /** 文档显式策略 > 库默认 > AUTO。 */
    private SliceMode resolveSliceMode(String requested, String libraryId) {
        SliceMode mode = SliceMode.of(requested);
        if (mode == SliceMode.AUTO && libraryId != null && !libraryId.isBlank()) {
            KbLibraryVO lib = consoleQuery.selectLibrary(libraryId);
            if (lib != null && lib.sliceMode() != null) {
                mode = SliceMode.of(lib.sliceMode());
            }
        }
        return mode;
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}
