package com.hiox.server.api.vo;

/**
 * 知识库检索测试命中条目（与线上融合检索同口径：RRF 融合 + 可选重排精排）。
 *
 * @param docId   命中文档 ID
 * @param title   文档标题
 * @param snippet 命中片段摘要
 * @param pageNo  命中页码（0 表示无页码）
 * @param score   融合后证据分（0~1；重排模式为重排相关分，RRF 模式为归一融合分）
 */
public record KbSearchHitVO(String docId, String title, String snippet, Integer pageNo, double score) {
}
