package com.hiox.rag;

/**
 * 知识块：摄取管线的最小产物单元。
 * prod 演进：增加 version/pageNo/sectionPath/embedding 等字段（架构文档 §9.2）。
 */
public record Chunk(String docId, String title, int pageNo, String text) {
}
