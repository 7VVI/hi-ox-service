package com.hiox.storage.mysql.vo;

import java.util.List;

/** 知识库详情 VO：库元信息 + 库内文档。 */
public record KbLibraryDetailVO(KbLibraryVO library, List<KbDocVO> documents) {
}
