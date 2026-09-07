package com.hiox.storage.mysql.vo;

/** FAQ 新增/编辑请求 VO。 */
public record FaqSaveReqVO(String question, String answer, String productLine, String category) {
}
