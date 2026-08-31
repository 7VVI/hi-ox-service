package com.hiox.rag.parse;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParsingSupportTest {

    @Test
    void tikaFormFeedNormalizedToPageMarkers() {
        String raw = "第一页内容\n\n\f第二页内容\f第三页";
        String out = TikaDocumentParser.normalizePages(raw);
        assertTrue(out.contains("[page:1]"));
        assertTrue(out.contains("[page:2]"));
        assertTrue(out.contains("[page:3]"));
        assertTrue(out.indexOf("第一页") < out.indexOf("[page:2]"));
        assertTrue(!out.contains("\f"), "form feed 应被替换干净");
    }

    @Test
    void singlePageContentHasNoMarker() {
        String out = TikaDocumentParser.normalizePages("只有一段内容");
        assertEquals("只有一段内容", out);
    }

    @Test
    void paddleOcrResponseParsing() {
        String json = """
                {"code":0,"results":[[{"text":"HT-2000","confidence":0.98},
                                       {"text":"续航 45min","confidence":0.95}]]}
                """;
        String text = PaddleOcrClient.parseResp(json);
        assertTrue(text.contains("HT-2000"));
        assertTrue(text.contains("45min"));
    }
}
