package com.hiox.server.service.console;

import com.hiox.storage.mysql.vo.KbChunkPageVO;
import com.hiox.storage.mysql.vo.KbLibraryDetailVO;
import com.hiox.storage.mysql.vo.KbLibraryIdVO;
import com.hiox.storage.mysql.vo.KbLibrarySaveReqVO;
import com.hiox.storage.mysql.vo.KbLibraryVO;

import java.util.List;

/** 知识库实体服务：库 CRUD + 库内文档 + 切片浏览。 */
public interface ConsoleKbLibraryService {

    List<KbLibraryVO> list();

    /** 创建/更新（libraryId 为空时生成），返回库 ID。 */
    KbLibraryIdVO save(KbLibrarySaveReqVO req);

    void delete(String libraryId);

    /** 库详情 + 库内文档。 */
    KbLibraryDetailVO detailWithDocuments(String libraryId);

    /** 文档切片分页（q 模糊匹配标题/正文，page 从 1 起）。 */
    KbChunkPageVO chunkPage(String docId, String query, int page, int size);
}
