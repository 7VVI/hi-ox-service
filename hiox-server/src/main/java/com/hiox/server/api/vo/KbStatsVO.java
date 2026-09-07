package com.hiox.server.api.vo;

import java.util.Map;

/** 知识库统计 VO：总分块数 + 各文档分块数。 */
public record KbStatsVO(int totalChunks, Map<String, Integer> documents) {
}
