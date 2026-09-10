package com.hiox.storage.mysql.vo;

import java.util.List;

/** 切片分页 VO（按 chunk_id 升序 = 文档内切片顺序）。 */
public record KbChunkPageVO(long total, List<KbChunkItemVO> items) {
}
