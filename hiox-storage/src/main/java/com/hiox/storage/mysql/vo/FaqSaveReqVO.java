package com.hiox.storage.mysql.vo;

/** FAQ 新增/编辑请求 VO（id 为空 = 新增；非空 = 编辑，按旧 id 删后重插；字符串传递保证精度）。 */
public record FaqSaveReqVO(String id, String question, String answer, String productLine, String category) {
}
