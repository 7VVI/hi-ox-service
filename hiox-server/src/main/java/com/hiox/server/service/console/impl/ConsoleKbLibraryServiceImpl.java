package com.hiox.server.service.console.impl;

import com.hiox.common.Json;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.service.console.ConsoleKbLibraryService;
import com.hiox.server.service.graph.GraphWikiPurgeService;
import com.hiox.storage.mysql.leaf.LeafIdGenerator;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import com.hiox.storage.mysql.mapper.KbChunkMapper;
import com.hiox.storage.mysql.mapper.KbDocumentMapper;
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
 * 图谱/Wiki 开关从关到开时对库内 READY 文档整体入队派生任务；删除库时级联清理图谱与 wiki 页。
 */
@Service
public class ConsoleKbLibraryServiceImpl implements ConsoleKbLibraryService {

    private final ConsoleQueryMapper consoleQuery;
    private final KbChunkMapper kbChunks;
    private final KbDocumentMapper kbDocuments;
    private final LeafIdGenerator leaf;
    private final GraphWikiPurgeService purgeService;

    public ConsoleKbLibraryServiceImpl(ConsoleQueryMapper consoleQuery, KbChunkMapper kbChunks,
                                       KbDocumentMapper kbDocuments, LeafIdGenerator leaf,
                                       GraphWikiPurgeService purgeService) {
        this.consoleQuery = consoleQuery;
        this.kbChunks = kbChunks;
        this.kbDocuments = kbDocuments;
        this.leaf = leaf;
        this.purgeService = purgeService;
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
        boolean creating = req.libraryId() == null || req.libraryId().isBlank();
        String libraryId = creating ? String.valueOf(leaf.nextId("kb_library")) : req.libraryId().trim();
        int graphEnabled = flag(req.graphEnabled());
        int wikiEnabled = flag(req.wikiEnabled());
        // 编辑时未提交的开关/本体保持库上现值（前端表单总是全量提交，这里是兜底保护）
        KbLibraryVO existing = creating ? null : consoleQuery.selectLibrary(libraryId);
        if (existing != null) {
            if (req.graphEnabled() == null) {
                graphEnabled = existing.graphEnabled();
            }
            if (req.wikiEnabled() == null) {
                wikiEnabled = existing.wikiEnabled();
            }
        }
        try {
            consoleQuery.upsertLibrary(libraryId, name, nz(req.description()),
                    nz(req.embedModel()), orDefault(req.sliceMode(), "AUTO"),
                    Json.toJson(req.sliceConfig() == null ? Map.of() : req.sliceConfig()),
                    req.enabled() == null ? 1 : (req.enabled() != 0 ? 1 : 0),
                    graphEnabled, wikiEnabled,
                    req.ontology() == null || req.ontology().isBlank()
                            ? (existing == null ? "{}" : nz(existing.ontology()))
                            : req.ontology());
        } catch (Exception e) {
            throw new ConsoleException("知识库保存失败：" + e.getMessage(), 500);
        }
        // 开关从关到开：对库内 READY 文档整体入队派生任务（Worker 按 PENDING 认领）
        boolean graphTurnedOn = graphEnabled == 1 && (existing == null || existing.graphEnabled() == 0);
        boolean wikiTurnedOn = wikiEnabled == 1 && (existing == null || existing.wikiEnabled() == 0);
        try {
            if (graphTurnedOn) {
                kbDocuments.enqueueGraphForLibrary(libraryId);
            }
            if (wikiTurnedOn) {
                kbDocuments.enqueueWikiForLibrary(libraryId);
            }
        } catch (Exception e) {
            throw new ConsoleException("派生任务入队失败（可稍后在图谱/Wiki 页重试）：" + e.getMessage(), 500);
        }
        return new KbLibraryIdVO(libraryId);
    }

    @Override
    public void delete(String libraryId) {
        try {
            // 先清派生数据（图谱子图 + wiki 页/向量），再删库行
            purgeService.purgeLibrary(libraryId);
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

    private static int flag(Integer v) {
        return v == null ? 0 : (v != 0 ? 1 : 0);
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    private static String orDefault(String s, String def) {
        return s == null || s.isBlank() ? def : s.trim();
    }
}
