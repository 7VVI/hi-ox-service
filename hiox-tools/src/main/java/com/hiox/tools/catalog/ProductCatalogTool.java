package com.hiox.tools.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.agent.dto.Attachment;
import com.hiox.agent.tool.JsonSchemaBuilder;
import com.hiox.agent.tool.AgentTool;
import com.hiox.agent.tool.ToolContext;
import com.hiox.agent.tool.ToolResult;
import com.hiox.agent.tool.ToolSpec;
import com.hiox.common.spi.Capability;

import java.util.ArrayList;
import java.util.List;

/**
 * product_catalog（R1）：查询在售测绘设备，命中即返回 PRODUCT_CARD 附件。
 * 卡片数据只允许来自仓储白名单——模型不能发明商品。
 */
@Capability(com.hiox.agent.tool.Tool.class)
public final class ProductCatalogTool implements AgentTool {

    private final ProductRepository repo;

    public ProductCatalogTool(ProductRepository repo) {
        this.repo = repo;
    }

    @Override
    public ToolSpec.Policy policy() {
        return ToolSpec.Policy.parallel(3000, 8, 2000);
    }

    @Override
    public ToolSpec spec() {
        var schema = JsonSchemaBuilder.object();
        JsonSchemaBuilder.property(schema, "sku", "string", "精确SKU，如 P102");
        JsonSchemaBuilder.property(schema, "keyword", "string", "名称/类别关键词，如 无人机、RTK、全站仪");
        return new ToolSpec("product_catalog",
                "查询在售设备目录（无人机/GNSS RTK/全站仪等），"
                        + "命中后系统会向用户展示产品卡片。优先按 sku 精确查。",
                schema);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        List<ProductRepository.Product> hits = args.hasNonNull("sku") && !args.get("sku").asText().isBlank()
                ? repo.bySku(args.get("sku").asText()).map(List::of).orElse(List.of())
                : repo.search(args.path("keyword").asText(""), 3);

        if (hits.isEmpty()) {
            return ToolResult.text("[product_catalog] 未找到匹配产品。可建议用户换个关键词或浏览官网。");
        }
        var attachments = new ArrayList<Attachment>();
        var obs = new StringBuilder("[product_catalog] 命中 ").append(hits.size()).append(" 款：\n");
        for (var p : hits) {
            attachments.add(Attachment.productCard(p.sku(), p.name(), p.imageUrl(), p.detailUrl(), new java.util.LinkedHashMap<>(p.specs())));
            ctx.session().slots().put(com.hiox.agent.session.SlotMemory.LAST_PRODUCT_SKU, p.sku());
            ctx.session().slots().put(com.hiox.agent.session.SlotMemory.LAST_PRODUCT_NAME, p.name());
            obs.append("- ").append(p.name()).append('(').append(p.sku()).append(") ")
                    .append(p.specs()).append('\n');
        }
        return ToolResult.withAttachments(obs.toString(), attachments);
    }
}
