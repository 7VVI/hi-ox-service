package com.hiox.storage.mysql.vo;

/** FAQ 列表行 VO（id 为 Milvus 自增主键）。 */
public record FaqRowVO(
        long id,
        String question,
        String answer,
        String source,
        String category,
        String productLine,
        String problemType) {
}
