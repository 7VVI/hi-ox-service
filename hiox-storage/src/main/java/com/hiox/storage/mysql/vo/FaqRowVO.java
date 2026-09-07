package com.hiox.storage.mysql.vo;

/** FAQ 列表行 VO。 */
public record FaqRowVO(
        String question,
        String answer,
        String source,
        String category,
        String productLine,
        String problemType) {
}
