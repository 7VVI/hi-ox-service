package com.hiox.agent.dto;

/** 知识引用（RAG 溯源）。refIndex 与证据块编号 [E1..En] 一一对应。 */
public record Citation(int refIndex, String docId, String title, Integer page, String snippet) {
}
