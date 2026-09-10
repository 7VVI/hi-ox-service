package com.hiox.tools.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * web_search（R4）：编排多家 SearchEngineProvider。
 * 策略：按 priority 依次尝试（configured 且未熔断），首家拿到≥1条结果即返回；
 * 全部失败返回明确的"暂不可用"观察，由模型体面告知用户。
 */
@Capability(com.hiox.agent.tool.Tool.class)
public final class WebSearchTool implements AgentTool {

    private static final Logger log = LoggerFactory.getLogger(WebSearchTool.class);

    /** 供应商熔断：连续失败 3 次 → 冷却 60s 直接跳过。 */
    private final com.hiox.common.resilience.CircuitBreaker breaker =
            new com.hiox.common.resilience.CircuitBreaker("web-search-aggregate", 10, 3, 0.5d,
                    Duration.ofSeconds(60));

    private final List<SearchEngineProvider> providers;
    private final long perCallTimeoutMs;

    public WebSearchTool(List<SearchEngineProvider> providers, long perCallTimeoutMs) {
        this.providers = providers.stream()
                .sorted(java.util.Comparator.comparingInt(p ->
                        p.getClass().getAnnotation(Capability.class) == null ? 100
                                : p.getClass().getAnnotation(Capability.class).priority()))
                .toList();
        this.perCallTimeoutMs = perCallTimeoutMs;
    }

    @Override
    public ToolSpec.Policy policy() {
        return ToolSpec.Policy.parallel(6000, 6, 4000);
    }

    @Override
    public ToolSpec spec() {
        var schema = JsonSchemaBuilder.object();
        JsonSchemaBuilder.required(schema, "query");
        JsonSchemaBuilder.property(schema, "query", "string", "搜索关键词或完整问题");
        JsonSchemaBuilder.property(schema, "topK", "integer", "希望的结果条数(1-8)");
        return new ToolSpec("web_search",
                "联网搜索行业规范、政策更新、公开资料。回答时效性问题前调用；"
                        + "引用结果时向用户说明来源与日期。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String query = args.path("query").asText("");
        int topK = Math.min(8, Math.max(1, args.path("topK").asInt(4)));

        if (!breaker.tryAcquire()) {
            return ToolResult.text("[web_search] 联网搜索暂时不可用（冷却中）。请基于知识库回答并如实说明。");
        }
        for (var p : providers) {
            if (!p.configured()) {
                continue; // 未配 key 的供应者静默跳过
            }
            try {
                List<SearchEngineProvider.WebHit> hits =
                        p.search(new SearchEngineProvider.WebQuery(query, topK, false),
                                Duration.ofMillis(perCallTimeoutMs))
                                .get(perCallTimeoutMs + 500, TimeUnit.MILLISECONDS);
                if (hits.isEmpty()) {
                    log.info("[web_search] '{}' empty from {}", query, p.name());
                    continue;
                }
                breaker.onSuccess();
                return ToolResult.text(hits.size() + " 条联网结果:\n"
                        + hits.stream()
                        .map(h -> "- 《" + h.title() + "》(" + h.sourceName() + ") "
                                + h.snippet() + "\n  来源: " + h.url())
                        .reduce("", (a, b) -> a + b + "\n"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("[web_search] provider '{}' failed: {}", p.name(), e.toString());
            }
        }
        breaker.onFailure();
        return ToolResult.text("[web_search] 所有搜索服务暂时不可用。请基于已有资料回答，"
                + "无法回答时如实告知用户稍后再试。");
    }
}
