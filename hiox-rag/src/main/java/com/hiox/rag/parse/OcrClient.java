package com.hiox.rag.parse;

/** OCR 端口：扫描件/图片页的文字识别（架构文档 §9.2 PaddleOCR HTTP 服务形态）。 */
public interface OcrClient {

    boolean configured();

    /** @return 识别文本；失败返回空串（由调用方决定降级路径） */
    String recognize(byte[] image);

    static OcrClient none() {
        return new OcrClient() {
            @Override public boolean configured() { return false; }
            @Override public String recognize(byte[] image) { return ""; }
        };
    }
}
