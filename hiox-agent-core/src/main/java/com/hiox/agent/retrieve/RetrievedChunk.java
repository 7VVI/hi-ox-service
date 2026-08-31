package com.hiox.agent.retrieve;

/**
 * 检索命中块。docId/pageNo 支撑引用溯源，score 统一在 0~1 便于跨源比较。
 */
public record RetrievedChunk(String docId, String title, String snippet, Integer pageNo, double score) {
}
