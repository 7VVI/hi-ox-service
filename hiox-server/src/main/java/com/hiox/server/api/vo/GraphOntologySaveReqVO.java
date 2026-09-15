package com.hiox.server.api.vo;

/**
 * 本体保存请求 VO。
 */
public record GraphOntologySaveReqVO(
        /** 本体 JSON 串（entityTypes/relationTypes 结构；空串 = 清空为自由抽取） */
        String ontology) {
}
