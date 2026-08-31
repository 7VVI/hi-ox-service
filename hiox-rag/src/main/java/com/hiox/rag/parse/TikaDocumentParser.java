package com.hiox.rag.parse;

import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.sax.BodyContentHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.ContentHandler;

import java.io.ByteArrayInputStream;

/**
 * Apache Tika 自动识别解析器：PDF / Word / Excel / PPT / HTML / TXT 全覆盖。
 * PDF 场景下 Tika 会以 \f（form feed）分隔页，本实现将其规范化为 [page:n] 标记，
 * 供 Chunker 保留"引用可跳页码"的溯源能力。
 */
public final class TikaDocumentParser implements DocumentParser {

    private static final Logger log = LoggerFactory.getLogger(TikaDocumentParser.class);

    /** 单文档解析上限（防止恶意超大文件拖垮摄取线程）。 */
    public static final int MAX_CHARS = 400_000;

    @Override
    public boolean supports(String filename, String mime) {
        String n = (filename == null ? "" : filename).toLowerCase();
        return n.endsWith(".pdf") || n.endsWith(".doc") || n.endsWith(".docx")
                || n.endsWith(".xls") || n.endsWith(".xlsx")
                || n.endsWith(".ppt") || n.endsWith(".pptx")
                || n.endsWith(".html") || n.endsWith(".htm")
                || n.endsWith(".rtf");
    }

    @Override
    public String parse(byte[] data, String filename, String mime) throws Exception {
        ContentHandler handler = new BodyContentHandler(MAX_CHARS);
        var parser = new AutoDetectParser();
        Metadata md = new Metadata();
        if (mime != null && !mime.isBlank()) {
            md.set(Metadata.CONTENT_TYPE, mime);
        }
        try (var in = new ByteArrayInputStream(data)) {
            parser.parse(in, handler, md);
        }
        String raw = handler.toString();
        log.info("[tika] parsed {} → {} chars", filename, raw.length());
        return normalizePages(raw);
    }

    /** \f 页分隔符 → [page:n] 行；同时压缩连续空行。 */
    static String normalizePages(String tikaText) {
        String[] rawPages = tikaText.split("\f");
        var sb = new StringBuilder(tikaText.length() + 64);
        int page = 1;
        for (String p : rawPages) {
            String body = p.replaceAll("\\n{3,}", "\n\n").trim();
            if (!body.isEmpty()) {
                if (page > 1) {
                    sb.append('\n');
                }
                if (rawPages.length > 1) {
                    sb.append("[page:").append(page).append("]\n");
                }
                sb.append(body).append('\n');
            }
            page++;
        }
        return sb.toString().trim();
    }
}
