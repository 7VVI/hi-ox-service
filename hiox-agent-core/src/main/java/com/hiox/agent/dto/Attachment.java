package com.hiox.agent.dto;

import java.util.Map;

/**
 * 富媒体附件（架构文档 §12）。url 由服务端签发/解析，
 * assetRef 是稳定的业务引用（product:P102 / doc:D55），便于审计与前端幂等渲染。
 */
public record Attachment(Kind kind, String title, String assetRef, String url, Map<String, Object> meta) {

    public enum Kind {PRODUCT_CARD, DOCUMENT, IMAGE, LINK}

    public static Attachment productCard(String sku, String title, String imageUrl, String detailUrl,
                                         Map<String, Object> specs) {
        return new Attachment(Kind.PRODUCT_CARD, title, "product:" + sku, imageUrl,
                Map.of("detailUrl", detailUrl == null ? "" : detailUrl, "specs", specs == null ? Map.of() : specs));
    }

    public static Attachment document(String docId, String title, String downloadUrl, String format, String size) {
        return new Attachment(Kind.DOCUMENT, title, "doc:" + docId, downloadUrl,
                Map.of("format", format == null ? "" : format, "size", size == null ? "" : size));
    }
}
