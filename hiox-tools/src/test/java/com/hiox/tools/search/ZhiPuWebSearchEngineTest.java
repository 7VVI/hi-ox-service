package com.hiox.tools.search;

import com.hiox.common.Json;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 智谱 search_result 响应解析：字段映射 / 摘要拼装 / topK 截断。 */
class ZhiPuWebSearchEngineTest {

    private static final String SAMPLE = """
            {"request_id":"r1","search_intent":"直达",
             "search_result":[
               {"title":"中海达年会","content":"公司发布 2026 年度战略。","link":"https://a.cn/x",
                "media":"新浪新闻","publish_date":"2026-08-01"},
               {"title":"RTK 价格","content":"R90 新品上市。","link":"https://b.cn/y"}
             ]}""";

    @Test
    void mapsFieldsAndBuildsSnippet() throws Exception {
        var hits = ZhiPuWebSearchEngine.parse(Json.MAPPER.readTree(SAMPLE), 8);

        assertEquals(2, hits.size());
        assertEquals("中海达年会", hits.get(0).title());
        assertEquals("https://a.cn/x", hits.get(0).url());
        assertEquals("公司发布 2026 年度战略。 [新浪新闻] 2026-08-01", hits.get(0).snippet());
        assertEquals("新浪新闻", hits.get(0).sourceName(), "媒体名应作为引用出处");

        assertEquals("RTK 价格", hits.get(1).title());
        assertEquals("R90 新品上市。", hits.get(1).snippet());
        assertEquals("智谱", hits.get(1).sourceName(), "无媒体字段时回落品牌名");
    }

    @Test
    void topKTruncates() throws Exception {
        List<SearchEngineProvider.WebHit> hits =
                ZhiPuWebSearchEngine.parse(Json.MAPPER.readTree(SAMPLE), 1);
        assertEquals(1, hits.size());
        assertEquals("中海达年会", hits.get(0).title());
    }

    @Test
    void missingSearchResultYieldsEmpty() throws Exception {
        assertEquals(0, ZhiPuWebSearchEngine.parse(Json.MAPPER.readTree("{\"x\":1}"), 5).size());
    }
}