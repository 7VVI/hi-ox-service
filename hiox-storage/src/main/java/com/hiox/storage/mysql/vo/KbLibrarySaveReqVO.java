package com.hiox.storage.mysql.vo;

/**
 * 知识库新建/设置请求 VO；enabled 为空 = 默认启用。
 * graphEnabled/wikiEnabled 为空 = 保持库上现值（新建默认关）；ontology 为库级本体 JSON 串（空 = 保持现值）。
 */
public record KbLibrarySaveReqVO(
        String libraryId,
        String name,
        String description,
        String embedModel,
        String sliceMode,
        java.util.Map<String, Object> sliceConfig,
        Integer enabled,
        Integer graphEnabled,
        Integer wikiEnabled,
        String ontology) {
}
