package com.hiox.storage.mysql.vo;

import java.util.List;

/** FAQ 删除请求 VO（支持单条/批量：ids 为 Milvus 自增 id 的字符串列表）。 */
public record FaqDeleteReqVO(List<String> ids) {
}
