package com.hiox.server.service.console.impl;

import com.hiox.common.Json;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.service.console.ConsoleKbLibraryService;
import com.hiox.storage.mysql.leaf.LeafIdGenerator;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import com.hiox.storage.mysql.mapper.KbChunkMapper;
import com.hiox.storage.mysql.vo.KbChunkItemVO;
import com.hiox.storage.mysql.vo.KbChunkPageVO;
import com.hiox.storage.mysql.vo.KbDocVO;
import com.hiox.storage.mysql.vo.KbLibraryDetailVO;
import com.hiox.storage.mysql.vo.KbLibraryIdVO;
import com.hiox.storage.mysql.vo.KbLibrarySaveReqVO;
import com.hiox.storage.mysql.vo.KbLibraryVO;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 知识库实体服务实现：库 CRUD + 库内文档查询 + 切片浏览。
 * 新建库的 ID 由 Leaf 号段发号（kb_library 号段，纯数字递增）。
 */
@Service
public class ConsoleKbLibraryServiceImpl implements ConsoleKbLibraryService {

    private final ConsoleQueryMapper consoleQuery;
    private final KbChunkMapper kbChunks;
    private final LeafIdGenerator leaf;

    public ConsoleKbLibraryServiceImpl(ConsoleQueryMapper consoleQuery, KbChunkMapper kbChunks, LeafIdGenerator leaf) {
        this.consoleQuery = consoleQuery;
        this.kbChunks = kbChunks;
        this.leaf = leaf;
    }

    @Override
    public List<KbLibraryVO> list() {
        return consoleQuery.selectLibraries();
    }

    @Override
    public KbLibraryIdVO save(KbLibrarySaveReqVO req) {
        String name = nz(req.name());
        if (name.isEmpty()) {
            throw new ConsoleException("知识库名称必填");
        }
        // 新建 = Leaf 号段纯数字 ID；编辑保留原 ID
        String libraryId = req.libraryId() == null || req.libraryId().isBlank()
                ? String.valueOf(leaf.nextId("kb_library")) : req.libraryId().trim();
        try {
            consoleQuery.upsertLibrary(libraryId, name, nz(req.description()),
                    nz(req.embedModel()), orDefault(req.sliceMode(), "AUTO"),
                    Json.toJson(req.sliceConfig() == null ? Map.of() : req.sliceConfig()),
                    req.enabled() == null ? 1 : (req.enabled() != 0 ? 1 : 0));
        } catch (Exception e) {
            throw new ConsoleException("知识库保存失败：" + e.getMessage(), 500);
        }
        return new KbLibraryIdVO(libraryId);
    }

    @Override
    public void delete(String libraryId) {
        try {
            consoleQuery.deleteLibrary(libraryId);
        } catch (Exception e) {
            throw new ConsoleException("知识库删除失败：" + e.getMessage(), 500);
        }
    }

    @Override
    public KbLibraryDetailVO detailWithDocuments(String libraryId) {
        KbLibraryVO lib = consoleQuery.selectLibrary(libraryId);
        if (lib == null) {
            throw ConsoleException.notFound("知识库");
        }
        List<KbDocVO> docs = consoleQuery.selectLibraryDocuments(libraryId);
        return new KbLibraryDetailVO(lib, docs);
    }

    @Override
    public KbChunkPageVO chunkPage(String docId, String query, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 200);
        int safePage = Math.max(page, 1);
        String q = query == null ? "" : query.trim();
        long total = kbChunks.countByDocument(docId, q);
        List<KbChunkItemVO> items = kbChunks.selectByDocument(docId, q, safeSize,
                (long) (safePage - 1) * safeSize);
        return new KbChunkPageVO(total, items);
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    private static String orDefault(String s, String def) {
        return s == null || s.isBlank() ? def : s.trim();
    }
}
