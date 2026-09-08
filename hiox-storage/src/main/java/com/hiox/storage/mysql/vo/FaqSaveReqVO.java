package com.hiox.storage.mysql.vo;

/** FAQ 新增/编辑请求 VO（id 为空 = 新增；非空 = 编辑，按旧 id 删后重插）。 */
public record FaqSaveReqVO(Long id, String question, String answer, String productLine, String category) {
}
