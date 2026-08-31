package com.hiox.rag;

import com.hiox.agent.retrieve.RetrievedChunk;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LexicalHybridRetrieverTest {

    private ChunkStore seed() {
        var store = new InMemoryChunkStore();
        var ingest = new IngestService(store);
        ingest.ingestText("D55", "HT-2000 操作手册 v3.2", """
                [page:1]
                HT-2000 航测无人机使用说明。

                电池与续航：标配 5200mAh 智能电池，正常作业条件下续航约 45 分钟，
                抗风 5 级时续航下降约 20%。

                [page:2]
                安装步骤：先安装机臂并锁紧，再接入云台与镜头，最后校准指南针。
                """);
        ingest.ingestText("D12", "RTK 接收机 R90 快速指南", """
                R90 支持 BDS/GPS/GLONASS/Galileo 四星，静态测量水平精度 2.5mm+1ppm。
                基准站架设需严格对中整平。
                """);
        return store;
    }

    @Test
    void chineseQueryWithoutTokenizer_stillMatchesViaBigrams() {
        var retriever = new LexicalHybridRetriever(seed());
        List<RetrievedChunk> hits = retriever.search("HT-2000 续航多久 电池多大",
                3, Duration.ofSeconds(2));

        assertEquals(1, hits.size(), "应只命中手册块: " + hits);
        assertEquals("D55", hits.get(0).docId());
        assertTrue(hits.get(0).score() > 0.3, "覆盖度高时分数应显著: " + hits.get(0).score());
        assertTrue(hits.get(0).snippet().contains("续航"));
    }

    @Test
    void unrelatedQuery_scoresBelowThreshold() {
        var retriever = new LexicalHybridRetriever(seed());
        List<RetrievedChunk> hits = retriever.search("今天天气怎么样 附近景点推荐",
                3, Duration.ofSeconds(2));
        assertTrue(hits.isEmpty() || hits.stream().allMatch(h -> h.score()
                        < retriever.lowScoreThreshold()),
                "无关问题不应给出高分证据");
    }

    @Test
    void reingestSameDoc_isIdempotentInStore() {
        var store = new InMemoryChunkStore();
        var ingest = new IngestService(store);
        ingest.ingestText("X", "t", "段落一。\n\n段落二。");
        int afterFirst = store.count();
        ingest.ingestText("X", "t", "段落一。\n\n段落二。");
        assertEquals(afterFirst, store.count(), "同文档重复摄取不叠加");
    }
}
