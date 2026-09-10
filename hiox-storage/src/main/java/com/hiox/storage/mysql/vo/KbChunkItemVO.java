package com.hiox.storage.mysql.vo;

/** 切片明细行 VO（文档分片浏览器用）。 */
public record KbChunkItemVO(
        long chunkId,
        Integer pageNo,
        String title,
        String content) {
}
