package com.hiox.storage.mysql.vo;

/** 知识库新建/设置请求 VO；enabled 为空 = 默认启用。 */
public record KbLibrarySaveReqVO(
        String libraryId,
        String name,
        String description,
        String embedModel,
        String sliceMode,
        java.util.Map<String, Object> sliceConfig,
        Integer enabled) {
}
