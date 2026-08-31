package com.hiox.rag.parse;

/**
 * 文档解析端口（架构文档 §9.2 摄取管线第 1 步）。
 * 输出纯文本，页边界统一为 "[page:n]" 独立行标记，由下游 Chunker 消费。
 */
public interface DocumentParser {

    boolean supports(String filename, String mime);

    /**
     * @throws Exception 解析失败（调用方按文件级降级处理）
     */
    String parse(byte[] data, String filename, String mime) throws Exception;
}
