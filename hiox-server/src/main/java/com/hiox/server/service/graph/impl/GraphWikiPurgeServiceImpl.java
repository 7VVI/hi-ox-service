package com.hiox.server.service.graph.impl;

import com.hiox.server.service.graph.GraphWikiPurgeService;
import com.hiox.storage.graph.Neo4jGraphStore;
import com.hiox.storage.milvus.KbWikiMilvusStore;
import com.hiox.storage.mysql.mapper.KbChunkMapper;
import com.hiox.storage.mysql.mapper.KbWikiPageMapper;
import com.hiox.storage.mysql.vo.KbChunkItemVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 图谱 / Wiki 派生数据级联清理实现。
 */
@Component
public class GraphWikiPurgeServiceImpl implements GraphWikiPurgeService {

    private static final Logger log = LoggerFactory.getLogger(GraphWikiPurgeServiceImpl.class);

    private final Neo4jGraphStore graphStore;
    private final KbChunkMapper kbChunks;
    private final KbWikiPageMapper wikiPages;
    private final KbWikiMilvusStore wikiVectors;

    public GraphWikiPurgeServiceImpl(Neo4jGraphStore graphStore, KbChunkMapper kbChunks,
                                     KbWikiPageMapper wikiPages, KbWikiMilvusStore wikiVectors) {
        this.graphStore = graphStore;
        this.kbChunks = kbChunks;
        this.wikiPages = wikiPages;
        this.wikiVectors = wikiVectors;
    }

    /** 文档删除/重传前调用：摘除该文档对图谱的贡献并删除派生 wiki 页。 */
    @Override
    public void purgeDoc(String libraryId, String docId) {
        if (libraryId == null || libraryId.isBlank()) {
            return;
        }
        // 先取 chunk id 列表（文档删除后不可再查）
        List<String> chunkIds = List.of();
        try {
            chunkIds = kbChunks.selectByDocument(docId, "", Integer.MAX_VALUE, 0).stream()
                    .map(c -> String.valueOf(c.chunkId())).toList();
        } catch (Exception ignoreLookup) {
            // 查不到按空处理：图谱中残留出处由检索端失效 id 过滤兜底
        }
        if (graphStore.available()) {
            try {
                graphStore.purgeDoc(libraryId, docId, chunkIds);
            } catch (Exception e) {
                log.warn("[graph-wiki] 图谱清理失败 library={} doc={}: {}", libraryId, docId, e.toString());
            }
        }
        try {
            wikiPages.selectByLibrary(libraryId).stream()
                    .filter(p -> docId.equals(p.getDocId()))
                    .forEach(p -> {
                        wikiPages.deleteById(p.getPageId());
                        wikiVectors.removeByPage(p.getPageId());
                    });
        } catch (Exception e) {
            log.warn("[graph-wiki] wiki 页清理失败 library={} doc={}: {}", libraryId, docId, e.toString());
        }
    }

    /** 库删除时调用：清空该库子图与全部 wiki 页。 */
    @Override
    public void purgeLibrary(String libraryId) {
        if (graphStore.available()) {
            try {
                graphStore.purgeLibrary(libraryId);
            } catch (Exception e) {
                log.warn("[graph-wiki] 库子图清理失败 library={}: {}", libraryId, e.toString());
            }
        }
        try {
            wikiPages.selectByLibrary(libraryId).forEach(p -> {
                wikiPages.deleteById(p.getPageId());
                wikiVectors.removeByPage(p.getPageId());
            });
        } catch (Exception e) {
            log.warn("[graph-wiki] 库 wiki 页清理失败 library={}: {}", libraryId, e.toString());
        }
        try {
            wikiVectors.removeByLibrary(libraryId);
        } catch (Exception e) {
            log.warn("[graph-wiki] 库 wiki 向量清理失败 library={}: {}", libraryId, e.toString());
        }
    }
}
