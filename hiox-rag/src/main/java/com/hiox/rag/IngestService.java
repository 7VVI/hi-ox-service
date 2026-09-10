package com.hiox.rag;

import com.hiox.rag.parse.DocumentParser;
import com.hiox.rag.parse.OcrClient;
import com.hiox.rag.parse.TikaDocumentParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 摄取服务：文本/二进制 → 分块入库的最小闭环。
 *
 * 解析链：Tika(PDF/Office) → 空结果且配置了 OCR 时走扫描件识别 → 兜底按纯文本。
 * 摄取全程旁路（不在线问答路径上），失败可幂等重跑。
 */
public final class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);

    private final ChunkStore store;
    private final Chunker chunker;
    private final OcrClient ocr;

    public IngestService(ChunkStore store, Chunker chunker, OcrClient ocr) {
        this.store = store;
        this.chunker = chunker;
        this.ocr = ocr;
    }

    public IngestService(ChunkStore store) {
        this(store, Chunker.defaults(), OcrClient.none());
    }

    public int ingestText(String docId, String title, String plainText) {
        var chunks = chunker.split(docId, title, plainText);
        store.replaceDocument(docId, chunks);
        return chunks.size();
    }

    /**
     * 二进制文档摄取。@param mime 可空（由文件名推断兜底）。
     */
    public int ingestBinary(String docId, String title, byte[] data, String filename, String mime) {
        return ingestBinary(docId, title, data, filename, mime, null, null);
    }

    /**
     * 带切片策略的二进制摄取（后台知识库）。
     *
     * @param sliceMode   切片策略（null → AUTO 动态解析：表格类按行，其余标题段落）
     * @param sliceConfig 策略参数（CUSTOM 的 separator/min/max/overlap）
     */
    public int ingestBinary(String docId, String title, byte[] data, String filename, String mime,
                            SliceMode sliceMode, java.util.Map<String, Object> sliceConfig) {
        return ingestBinary(docId, title, data, filename, mime, sliceMode, sliceConfig, null);
    }

    /**
     * 带切片策略 + 文件元信息的二进制摄取（docId=sha256 内容寻址，元信息随文档行落库）。
     */
    public int ingestBinary(String docId, String title, byte[] data, String filename, String mime,
                            SliceMode sliceMode, java.util.Map<String, Object> sliceConfig,
                            ChunkStore.FileInfo fileInfo) {
        return ingestBinary(docId, title, data, filename, mime, sliceMode, sliceConfig, fileInfo, null);
    }

    /**
     * 带切片策略 + 文件元信息 + 向量模型的二进制摄取（embedding 为 null 时用默认向量模型）。
     */
    public int ingestBinary(String docId, String title, byte[] data, String filename, String mime,
                            SliceMode sliceMode, java.util.Map<String, Object> sliceConfig,
                            ChunkStore.FileInfo fileInfo, com.hiox.model.embed.EmbeddingClient embedding) {
        String text = extract(data, filename, mime);
        if (text.isBlank()) {
            log.warn("[ingest] {}({}) 解析结果为空，已跳过", title, filename);
            return 0;
        }
        SliceMode mode = sliceMode == null ? SliceMode.AUTO : sliceMode;
        if (mode == SliceMode.AUTO && SliceChunker.tabular(filename)) {
            mode = SliceMode.BY_LINE; // 动态解析：表格类按行
        }
        var chunks = SliceChunker.slice(docId, title, text, mode, sliceConfig);
        if (fileInfo != null) {
            store.replaceDocument(docId, chunks, fileInfo, embedding);
        } else {
            store.replaceDocument(docId, chunks, null, embedding);
        }
        log.info("[ingest] {} sliced by {}: {} chunks", docId, mode, chunks.size());
        return chunks.size();
    }

    private String extract(byte[] data, String filename, String mime) {
        List<DocumentParser> chain = List.of(new TikaDocumentParser());
        for (DocumentParser p : chain) {
            if (p.supports(filename, mime)) {
                try {
                    String text = p.parse(data, filename, mime);
                    if (!text.isBlank()) {
                        return text;
                    }
                } catch (Exception e) {
                    log.warn("[ingest] parser '{}' failed for {}: {}", p.getClass().getSimpleName(),
                            filename, e.toString());
                }
            }
        }
        // 扫描件兜底：Tika 抽不出文本的 PDF 走 OCR
        if (filename != null && filename.toLowerCase().endsWith(".pdf") && ocr.configured()) {
            log.info("[ingest] PDF 无文本层，尝试 OCR: {}", filename);
            return ocr.recognize(data);
        }
        // 最后按纯文本处理
        try {
            return new String(data, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
