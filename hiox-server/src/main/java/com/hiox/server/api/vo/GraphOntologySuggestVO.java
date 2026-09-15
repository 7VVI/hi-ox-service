package com.hiox.server.api.vo;

/**
 * AI 本体建议结果 VO：LLM 生成的本体草案（不落库，供前端编辑确认）。
 */
public record GraphOntologySuggestVO(
        /** 本体草案 JSON 原文（可能带围栏等杂讯，前端解析失败应提示重试） */
        String draft) {
}
