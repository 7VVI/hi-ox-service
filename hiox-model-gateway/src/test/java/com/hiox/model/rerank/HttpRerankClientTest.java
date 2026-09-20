package com.hiox.model.rerank;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 重排客户端：响应解析按文档位次对齐；noop 保序且 configured=false。 */
class HttpRerankClientTest {

    @Test
    void parseScoresAlignsByIndex() {
        String body = """
                {"results":[
                  {"index":2,"relevance_score":0.91},
                  {"index":0,"relevance_score":0.42}
                ]}
                """;
        double[] scores = HttpRerankClient.parseScores(body, 3);
        assertEquals(3, scores.length);
        assertEquals(0.42, scores[0], 1e-9);
        assertEquals(0.0, scores[1], 1e-9);
        assertEquals(0.91, scores[2], 1e-9);
    }

    @Test
    void parseScoresToleratesOutOfRangeAndMissing() {
        String body = """
                {"results":[
                  {"index":5,"relevance_score":0.9},
                  {"relevance_score":0.7},
                  {"index":1}
                ]}
                """;
        double[] scores = HttpRerankClient.parseScores(body, 2);
        assertEquals(0.0, scores[0], 1e-9);
        assertEquals(0.0, scores[1], 1e-9);
    }

    @Test
    void emptyDocsShortCircuits() {
        assertEquals(0, new HttpRerankClient("http://x", "k", "m").rerank("q", List.of()).length);
    }

    @Test
    void noopKeepsOrderAndIsNotConfigured() {
        RerankClient noop = RerankClient.noop();
        assertFalse(noop.configured());
        double[] scores = noop.rerank("q", List.of("a", "b", "c"));
        assertEquals(3, scores.length);
        assertTrue(scores[0] > scores[1] && scores[1] > scores[2]);
    }
}
