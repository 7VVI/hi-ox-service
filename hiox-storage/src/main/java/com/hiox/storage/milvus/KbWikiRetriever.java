package com.hiox.storage.milvus;

import com.hiox.agent.retrieve.RetrievedChunk;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Wiki 百科检索器：kb_wiki 集合语义检索（限开启 Wiki 的启用库），
 * 命中的百科页作为补充证据并入归并（title=「百科·页面标题」）。
 * Wiki 未启用/Milvus 不可用/无命中一律返回空列表（无崩溃原则）。
 */
public class KbWikiRetriever implements com.hiox.agent.retrieve.Retriever {

    private static final int SNIPPET_CHARS = 400;

    private final KbWikiMilvusStore store;
    /** 开启 Wiki 且启用的库 ID（实时读取，开关变更即时生效）。 */
    private final Supplier<List<String>> wikiLibraries;

    public KbWikiRetriever(KbWikiMilvusStore store, Supplier<List<String>> wikiLibraries) {
        this.store = store;
        this.wikiLibraries = wikiLibraries;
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
            for (KbWikiMilvusStore.WikiHit h : hits) {
                if (h.score() < lowScoreThreshold()) {
                    continue;
                }
                out.add(new RetrievedChunk(
                        h.docId() == null || h.docId().isBlank() ? "wiki-" + h.libraryId() : h.docId(),
                        "百科·" + h.title(),
                        snippet(h.content()),
                        null,
                        h.score()));
            }
            return out;
        } catch (Exception e) {
            // 无崩溃原则：检索失败返回空，回合按其余检索路继续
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
