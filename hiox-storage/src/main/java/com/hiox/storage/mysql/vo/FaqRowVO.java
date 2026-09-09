package com.hiox.storage.mysql.vo;

/**
 * FAQ 列表行 VO。
 * id 为 Milvus 自增主键（>2^53 超出 JS 安全整数范围），以字符串传递保证精度；
 * enabled 为启停状态（禁用的条目检索时被过滤）。
 */
public record FaqRowVO(
        String id,
        String question,
        String answer,
        String source,
        String category,
        String productLine,
        String problemType,
        boolean enabled) {
}
