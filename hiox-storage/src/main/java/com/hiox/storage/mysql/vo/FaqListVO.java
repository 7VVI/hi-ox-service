package com.hiox.storage.mysql.vo;

import java.util.List;

/** FAQ 列表 VO（Milvus 全量/过滤结果，非分页语义）。 */
public record FaqListVO(boolean available, long total, List<FaqRowVO> items) {
}
