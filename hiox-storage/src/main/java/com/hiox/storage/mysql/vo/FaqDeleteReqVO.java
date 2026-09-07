package com.hiox.storage.mysql.vo;

/** FAQ 删除请求 VO（source+question 精确匹配）。 */
public record FaqDeleteReqVO(String source, String question) {
}
