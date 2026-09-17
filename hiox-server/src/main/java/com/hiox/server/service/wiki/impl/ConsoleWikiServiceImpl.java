package com.hiox.server.service.wiki.impl;

import com.hiox.common.Json;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.api.vo.WikiLinkVO;
import com.hiox.server.api.vo.WikiPageDetailVO;
import com.hiox.server.api.vo.WikiPageListVO;
import com.hiox.server.api.vo.WikiPageItemVO;
import com.hiox.server.api.vo.WikiRebuildVO;
import com.hiox.server.api.vo.WikiSourceRefVO;
import com.hiox.server.api.vo.WikiUpdateReqVO;
import com.hiox.server.service.wiki.ConsoleWikiService;
import com.hiox.server.service.wiki.WikiGenerateService;
import com.hiox.server.service.wiki.WikiLinkify;
import com.hiox.storage.mysql.entity.KbWikiPageEntity;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import com.hiox.storage.mysql.mapper.KbDocumentMapper;
import com.hiox.storage.mysql.mapper.KbWikiPageMapper;
import com.hiox.storage.mysql.vo.KbLibraryVO;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wiki 后台服务实现：页面列表/阅读/手工编辑/删除、重建入队、互链刷新。
 */
@Service
public class ConsoleWikiServiceImpl implements ConsoleWikiService {

    private final ConsoleQueryMapper consoleQuery;
    private final KbWikiPageMapper wikiPages;
    private final KbDocumentMapper kbDocuments;
    private final WikiGenerateService generateService;
    /** wiki 向量镜像（全库重建前清空残留）。 */
    private final com.hiox.storage.milvus.KbWikiMilvusStore wikiVectors;

    public ConsoleWikiServiceImpl(ConsoleQueryMapper consoleQuery, KbWikiPageMapper wikiPages,
                                  KbDocumentMapper kbDocuments, WikiGenerateService generateService,
                                  com.hiox.storage.milvus.KbWikiMilvusStore wikiVectors) {
        this.consoleQuery = consoleQuery;
        this.wikiPages = wikiPages;
        this.kbDocuments = kbDocuments;
        this.generateService = generateService;
        this.wikiVectors = wikiVectors;
    }

    @Override
    public WikiPageListVO pages(String libraryId, String type, String query) {
        requireLibrary(libraryId);
        List<KbWikiPageEntity> all = wikiPages.selectByLibrary(libraryId);
        // 反链：slug → 指向它的页面数
        Map<String, Long> backlinks = new LinkedHashMap<>();
        for (KbWikiPageEntity p : all) {
            for (String link : WikiLinkify.parseAliases(p.getLinks())) {
                backlinks.merge(link, 1L, Long::sum);
            }
        }
        // 出链目标标题解析（slug → 标题）
        Map<String, String> titles = new HashMap<>();
        for (KbWikiPageEntity p : all) {
            titles.put(p.getSlug(), p.getTitle());
        }
        String q = query == null ? "" : query.trim().toLowerCase();
        List<WikiPageItemVO> rows = new ArrayList<>();
        for (KbWikiPageEntity p : all) {
            if (type != null && !type.isBlank() && !type.equals(p.getPageType())) {
                continue;
            }
            if (!q.isEmpty()
                    && !p.getTitle().toLowerCase().contains(q)
                    && !p.getSlug().toLowerCase().contains(q)) {
                continue;
            }
            rows.add(new WikiPageItemVO(
                    p.getPageId(),
                    p.getSlug(),
                    p.getTitle(),
                    p.getPageType(),
                    p.getCategory() == null ? "" : p.getCategory(),
                    p.getDocId(),
                    p.getVersion() == null ? 1 : p.getVersion(),
                    p.getUpdatedAt() == null ? "" : p.getUpdatedAt().toString(),
                    backlinks.getOrDefault(p.getSlug(), 0L),
                    WikiLinkify.parseAliases(p.getLinks()).stream()
                            .map(s -> new WikiLinkVO(s, titles.getOrDefault(s, s)))
                            .toList()));
        }
        return new WikiPageListVO(rows.size(), rows);
    }

    @Override
    public WikiPageDetailVO page(String libraryId, long pageId) {
        requireLibrary(libraryId);
        KbWikiPageEntity page = wikiPages.selectById(pageId);
        if (page == null || !page.getLibraryId().equals(libraryId)) {
            throw ConsoleException.notFound("Wiki 页面");
        }
        List<WikiSourceRefVO> sourceRefs = parseSourceRefs(page.getSourceRefs());
        // 反链列表 + 出链标题解析
        Map<String, String> titles = new HashMap<>();
        List<WikiLinkVO> backlinks = new ArrayList<>();
        for (KbWikiPageEntity p : wikiPages.selectByLibrary(libraryId)) {
            titles.put(p.getSlug(), p.getTitle());
            if (p.getPageId() != page.getPageId()
                    && WikiLinkify.parseAliases(p.getLinks()).contains(page.getSlug())) {
                backlinks.add(new WikiLinkVO(p.getSlug(), p.getTitle()));
            }
        }
        List<WikiLinkVO> outgoing = WikiLinkify.parseAliases(page.getLinks()).stream()
                .map(s -> new WikiLinkVO(s, titles.getOrDefault(s, s)))
                .toList();
        return new WikiPageDetailVO(
                page.getPageId(),
                page.getSlug(),
                page.getTitle(),
                page.getPageType(),
                page.getCategory() == null ? "" : page.getCategory(),
                page.getDocId(),
                page.getContent(),
                WikiLinkify.parseAliases(page.getAliases()),
                page.getVersion() == null ? 1 : page.getVersion(),
                page.getUpdatedAt() == null ? "" : page.getUpdatedAt().toString(),
                sourceRefs,
                backlinks,
                outgoing);
    }

    @Override
    public WikiPageDetailVO updatePage(String libraryId, long pageId, WikiUpdateReqVO req) {
        requireLibrary(libraryId);
        KbWikiPageEntity page = wikiPages.selectById(pageId);
        if (page == null || !page.getLibraryId().equals(libraryId)) {
            throw ConsoleException.notFound("Wiki 页面");
        }
        String newTitle = req.title() == null || req.title().isBlank() ? page.getTitle() : req.title().trim();
        String newContent = req.content() == null ? page.getContent() : req.content();
        if (newContent == null || newContent.isBlank()) {
            throw new ConsoleException("页面内容不能为空", 400);
        }
        page.setTitle(newTitle);
        page.setContent(newContent);
        page.setAliases(Json.toJson(req.aliases() == null
                ? WikiLinkify.parseAliases(page.getAliases()) : req.aliases()));
        generateService.afterManualEdit(libraryId, page);
        return page(libraryId, pageId);
    }

    @Override
    public void deletePage(String libraryId, long pageId) {
        requireLibrary(libraryId);
        KbWikiPageEntity page = wikiPages.selectById(pageId);
        if (page == null || !page.getLibraryId().equals(libraryId)) {
            throw ConsoleException.notFound("Wiki 页面");
        }
        generateService.deletePage(page);
    }

    @Override
    public WikiRebuildVO rebuild(String libraryId, String docId) {
        KbLibraryVO lib = requireLibrary(libraryId);
        // 显式重建 = 用户要求生成该库百科：库开关关闭时自动开启（同图谱重建语义，
        // 否则 PENDING 任务会被 Worker 的「仅处理已开启 Wiki 的库」条件永久跳过）
        if (lib.wikiEnabled() == 0) {
            try {
                consoleQuery.upsertLibrary(libraryId, lib.name(), lib.description(), lib.embedModel(),
                        lib.sliceMode(), lib.sliceConfig(), lib.enabled(), lib.graphEnabled(), 1,
                        lib.ontology());
            } catch (Exception e) {
                throw new ConsoleException("Wiki 开关开启失败：" + e.getMessage(), 500);
            }
        }
        int queued;
        if (docId == null || docId.isBlank()) {
            // 全库重建：先清空该库向量镜像（历史重建可能残留已失效 pageId 的向量），
            // 生成过程会对库内全部页面重新镜像
            try {
                wikiVectors.removeByLibrary(libraryId);
            } catch (Exception ignorePurge) {
                // 清理失败不阻塞：新生成页面仍会逐页镜像
            }
            queued = kbDocuments.enqueueWikiForLibrary(libraryId);
        } else {
            queued = kbDocuments.resetWikiQueue(docId);
        }
        return new WikiRebuildVO(queued);
    }

    @Override
    public WikiPageListVO refreshLinks(String libraryId) {
        requireLibrary(libraryId);
        generateService.refreshIndexAndLinks(libraryId);
        return pages(libraryId, null, "");
    }

    // ------------------------------------------------------------- internals

    /** 溯源 JSON 串 → VO 列表（损坏按空）。 */
    private static List<WikiSourceRefVO> parseSourceRefs(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return Json.MAPPER.readValue(json,
                    Json.MAPPER.getTypeFactory().constructCollectionType(List.class, WikiSourceRefVO.class));
        } catch (Exception brokenJson) {
            return List.of();
        }
    }

    private KbLibraryVO requireLibrary(String libraryId) {
        KbLibraryVO lib = consoleQuery.selectLibrary(libraryId);
        if (lib == null) {
            throw ConsoleException.notFound("知识库");
        }
        return lib;
    }
}
