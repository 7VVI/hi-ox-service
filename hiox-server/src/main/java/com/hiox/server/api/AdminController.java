package com.hiox.server.api;

import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.media.asr.AsrDispatcher;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.failover.FailoverChain;
import com.hiox.rag.ChunkStore;
import com.hiox.rag.IngestService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 运维端点（生产环境应在网关层加管理员鉴权）。 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final ExtensionRegistry registry;
    private final ToolRegistry tools;
    private final ChatModelClient modelChain;
    private final AsrDispatcher asr;
    private final ChunkStore kbChunks;
    private final IngestService ingest;
    private final com.hiox.storage.oss.ObjectStorage storage;
    private final com.hiox.server.service.FaqIngestService faqIngest;

    public AdminController(ExtensionRegistry registry, ToolRegistry tools,
                           ChatModelClient modelChain, AsrDispatcher asr,
                           ChunkStore kbChunks, IngestService ingest,
                           com.hiox.storage.oss.ObjectStorage storage,
                           com.hiox.server.service.FaqIngestService faqIngest) {
        this.registry = registry;
        this.tools = tools;
        this.modelChain = modelChain;
        this.asr = asr;
        this.kbChunks = kbChunks;
        this.ingest = ingest;
        this.storage = storage;
        this.faqIngest = faqIngest;
    }

    /** 手动重灌 FAQ 知识库（docs/faq 全量 docx，按 source 幂等覆盖）。 */
    @PostMapping("/faq/reingest")
    public Map<String, Object> reingestFaq() {
        return Map.of("status", "started", "counts", faqIngest.ingestAll());
    }

    @GetMapping("/plugins")
    public List<ExtensionRegistry.PluginSnapshot> plugins() {
        return registry.snapshot();
    }

    @PostMapping("/plugins/{pluginIdOrSimpleName}/disable")
    public ResponseEntity<Map<String, Object>> disable(@PathVariable String pluginIdOrSimpleName) {
        boolean ok = registry.disable(pluginIdOrSimpleName);
        return ok ? ResponseEntity.ok(Map.of("disabled", pluginIdOrSimpleName))
                : ResponseEntity.notFound().build();
    }

    @PostMapping("/plugins/{pluginIdOrSimpleName}/enable")
    public ResponseEntity<Map<String, Object>> enable(@PathVariable String pluginIdOrSimpleName) {
        boolean ok = registry.enable(pluginIdOrSimpleName);
        return ok ? ResponseEntity.ok(Map.of("enabled", pluginIdOrSimpleName))
                : ResponseEntity.notFound().build();
    }

    @GetMapping("/tools")
    public List<String> toolNames() {
        return tools.declarations().stream().map(d -> d.name()).toList();
    }

    @GetMapping("/models/health")
    public Map<String, Object> modelHealth() {
        var chainBreakers = modelChain instanceof FailoverChain fc
                ? fc.breakerSnapshots().stream()
                .map(s -> Map.of("model", s.name(), "state", s.state(),
                        "samples", s.samples(), "failures", s.failures()))
                .toList()
                : List.of();
        return Map.of(
                "primaryModel", modelChain.descriptor().name(),
                "breakers", chainBreakers,
                "asrProviders", asr.availableProviders());
    }

    // ===================================================== 知识库运营（文档解析上传即摄取）

    /**
     * 上传文档（PDF/Word/TXT/MD），解析→分块→入库，原文件归档对象存储。
     * 幂等：同 docId 重复上传 = 整文档重摄取。
     */
    @PostMapping(value = "/kb/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> uploadKbDoc(@RequestPart("file") MultipartFile file,
                                           @RequestParam(required = false) String docId,
                                           @RequestParam(required = false) String title) {
        if (file.isEmpty()) {
            return Map.of("error", "EMPTY_FILE");
        }
        String name = file.getOriginalFilename() == null ? "upload.bin" : file.getOriginalFilename();
        String finalDocId = (docId == null || docId.isBlank())
                ? ("DOC-" + name.replaceAll("[^A-Za-z0-9_-]", "-").toUpperCase())
                : docId;
        String finalTitle = (title == null || title.isBlank()) ? name : title;

        byte[] data;
        try {
            data = file.getBytes();
        } catch (Exception e) {
            return Map.of("error", "READ_FAILED");
        }

        // 原文件归档对象存储（kb/{docId}/{filename}）
        String ossKey = null;
        try {
            ossKey = storage.put("kb/" + finalDocId + "/" + name, data,
                    file.getContentType() == null ? "application/octet-stream" : file.getContentType());
        } catch (RuntimeException archiveFailed) {
            // 归档失败不阻塞文本入库（知识检索只依赖 chunk）
        }

        int chunks = ingest.ingestBinary(finalDocId, finalTitle, data, name, file.getContentType());
        var resp = new LinkedHashMap<String, Object>();
        resp.put("docId", finalDocId);
        resp.put("title", finalTitle);
        resp.put("chunks", chunks);
        resp.put("archivedOssKey", ossKey);
        return resp;
    }

    @GetMapping("/kb/stats")
    public Map<String, Object> kbStats() {
        var docs = new LinkedHashMap<String, Integer>();
        kbChunks.all().forEach(c -> docs.merge(c.docId(), 1, Integer::sum));
        return Map.of("totalChunks", kbChunks.count(), "documents", docs);
    }

    @DeleteMapping("/kb/documents/{docId}")
    public ResponseEntity<Map<String, Object>> deleteKbDoc(@PathVariable String docId) {
        long before = kbChunks.count();
        kbChunks.remove(docId);
        boolean removed = kbChunks.count() < before;
        return removed ? ResponseEntity.ok(Map.of("removed", docId))
                       : ResponseEntity.notFound().build();
    }
}
