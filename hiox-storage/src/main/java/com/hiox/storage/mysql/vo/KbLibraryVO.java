package com.hiox.storage.mysql.vo;

/** 知识库行 VO（列表与详情共用）；enabled=1/0 库级启停；ontology 为库级本体 JSON 串。 */
public record KbLibraryVO(
        String libraryId,
        String name,
        String description,
        String embedModel,
        String sliceMode,
        String sliceConfig,
        int enabled,
        int graphEnabled,
        int wikiEnabled,
        String ontology,
        String createdAt,
        long docCount,
        long chunkCount) {
}
