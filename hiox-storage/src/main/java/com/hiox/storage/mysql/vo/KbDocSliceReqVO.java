package com.hiox.storage.mysql.vo;

/** 文档切片策略设置请求 VO。 */
public record KbDocSliceReqVO(
        String libraryId,
        String sliceMode,
        java.util.Map<String, Object> sliceConfig) {
}
