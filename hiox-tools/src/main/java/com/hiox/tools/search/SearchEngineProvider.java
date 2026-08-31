package com.hiox.tools.search;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 联网搜索引擎供应商扩展点（R4 可扩展性核心：多家并存、按 priority 编排）。
 * 实现：博查 Bocha / Tavily / Serper / Bing 各一个类，互不影响。
 */
public interface SearchEngineProvider extends com.hiox.common.spi.ExtensionPoint {

    String name();

    /**
     * @return 命中列表；任何内部失败返回空列表而不是抛异常（转移由编排器控制不了 providers 内部）
     */
    CompletableFuture<List<WebHit>> search(WebQuery query, Duration budget);

    /** 配置是否齐备（如 apiKeyEnv 存在）；false 时被编排器跳过。 */
    default boolean configured() {
        return true;
    }

    record WebQuery(String text, int topK, boolean recency) {
    }

    /** 命中条目：仅携带可展示字段；content 由模型在观察里获得摘要而非原文全文。 */
    record WebHit(String title, String url, String snippet, String sourceName) {
    }
}
