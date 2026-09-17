package com.hiox.storage.milvus;

import com.hiox.agent.retrieve.RetrievedChunk;
import com.hiox.common.Json;
import com.hiox.storage.mysql.entity.KbWikiPageEntity;
import com.hiox.storage.mysql.mapper.KbWikiPageMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Wiki 百科检索器（参考 WeKnora wiki_boost + 互链结构）：kb_wiki 集合语义检索（限开启 Wiki 的启用库），
 * 命中的百科页作为补充证据并入归并；并沿命中页的出链做一跳扩展——命中词条的相关互链词条
 * 以衰减分（0.9×）一并带入，解决「相关知识散落在多页」的知识离散问题。
 * Wiki 未启用/Milvus 不可用/无命中一律返回空列表；扩展失败只影响扩展部分（无崩溃原则）。
 */
public class KbWikiRetriever implements com.hiox.agent.retrieve.Retriever {

    private static final int SNIPPET_CHARS = 400;
    /** 互链扩展：只取前 2 个命中页作出链源（避免 INDEX 页把全库链进来）。 */
    private static final int EXPAND_FROM_TOP = 2;
    /** 互链扩展：最多额外带回的词条数。 */
    private static final int EXPAND_MAX = 4;
    /** 扩展词条的分数衰减（略低于直接命中，仍参与归并竞争）。 */
    private static final double EXPAND_DECAY = 0.9d;

    private final KbWikiMilvusStore store;
    /** 开启 Wiki 且启用的库 ID（实时读取，开关变更即时生效）。 */
    private final Supplier<List<String>> wikiLibraries;
    /** wiki 页事实源（读取出链与扩展词条正文）。 */
    private final KbWikiPageMapper wikiPages;

    public KbWikiRetriever(KbWikiMilvusStore store, Supplier<List<String>> wikiLibraries,
                           KbWikiPageMapper wikiPages) {
        this.store = store;
        this.wikiLibraries = wikiLibraries;
        this.wikiPages = wikiPages;
    }

    @Override
    public List<RetrievedChunk> search(String query, int topK, Duration budget) {
        try {
            List<String> libs = wikiLibraries == null ? List.of() : wikiLibraries.get();
            if (libs.isEmpty() || !store.available()) {
                return List.of();
            }
            List<KbWikiMilvusStore.WikiHit> hits =
                    store.search(query, libs, topK, Math.max(100, budget.toMillis()));
            var out = new ArrayList<RetrievedChunk>(hits.size());
            Set<Long> seenPages = new HashSet<>();
            List<KbWikiMilvusStore.WikiHit> qualified = new ArrayList<>();
            for (KbWikiMilvusStore.WikiHit h : hits) {
                if (h.score() < lowScoreThreshold()) {
                    continue;
                }
                qualified.add(h);
                seenPages.add(h.pageId());
                out.add(new RetrievedChunk(
                        h.docId() == null || h.docId().isBlank() ? "wiki-" + h.libraryId() : h.docId(),
                        "百科·" + h.title(),
                        snippet(h.content()),
                        null,
                        h.score()));
            }
            expandLinkedPages(qualified, seenPages, out);
            return out;
        } catch (Exception e) {
            // 无崩溃原则：检索失败返回空，回合按其余检索路继续
            return List.of();
        }
    }

    /**
     * 互链扩展（知识离散治理）：命中词条的出链词条以衰减分带入。
     * 例：命中「system.query_log」→ 自动带出其互链的「ClickHouse」「query_id」等词条。
     */
    private void expandLinkedPages(List<KbWikiMilvusStore.WikiHit> qualified,
                                   Set<Long> seenPages, List<RetrievedChunk> out) {
        if (wikiPages == null || qualified.isEmpty() || out.size() >= EXPAND_MAX + qualified.size()) {
            return;
        }
        try {
            int expanded = 0;
            for (int i = 0; i < Math.min(EXPAND_FROM_TOP, qualified.size()) && expanded < EXPAND_MAX; i++) {
                KbWikiMilvusStore.WikiHit h = qualified.get(i);
                if ("INDEX".equals(h.pageType())) {
                    continue; // 索引页链向全库，不做扩展源
                }
                KbWikiPageEntity src = wikiPages.selectById(h.pageId());
                if (src == null) {
                    continue;
                }
                for (String slug : parseLinks(src.getLinks())) {
                    if (expanded >= EXPAND_MAX) {
                        break;
                    }
                    KbWikiPageEntity linked = wikiPages.selectBySlug(src.getLibraryId(), slug);
                    // 只扩展实体/摘要词条，跳过索引页与已命中页
                    if (linked == null || "INDEX".equals(linked.getPageType())
                            || !seenPages.add(linked.getPageId())) {
                        continue;
                    }
                    out.add(new RetrievedChunk(
                            linked.getDocId() == null || linked.getDocId().isBlank()
                                    ? "wiki-" + linked.getLibraryId() : linked.getDocId(),
                            "百科·" + linked.getTitle(),
                            snippet(linked.getContent()),
                            null,
                            h.score() * EXPAND_DECAY));
                    expanded++;
                }
            }
        } catch (Exception expandFailed) {
            // 扩展是增强项：失败不影响已命中的直接证据
        }
    }

    /** 出链 JSON 数组串 → slug 列表（损坏按空）。 */
    private static List<String> parseLinks(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            var out = new ArrayList<String>();
            Json.MAPPER.readTree(json).forEach(n -> {
                String s = n.asText("").trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            });
            return out;
        } catch (Exception broken) {
            return List.of();
        }
    }

    @Override
    public double lowScoreThreshold() {
        // 与 FAQ 同量纲：归一化 COSINE ≥ 0.72（原始余弦 ≥ 0.44）视为命中
        return 0.72d;
    }

    private static String snippet(String content) {
        String t = content == null ? "" : content.strip();
        return t.length() <= SNIPPET_CHARS ? t : t.substring(0, SNIPPET_CHARS);
    }
}
