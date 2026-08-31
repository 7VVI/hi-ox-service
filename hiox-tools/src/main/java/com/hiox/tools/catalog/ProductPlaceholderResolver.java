package com.hiox.tools.catalog;

import com.hiox.agent.dto.Attachment;
import com.hiox.agent.finalize.PlaceholderResolver;
import com.hiox.common.spi.Capability;

import java.util.Optional;

/**
 * 【产品:P102】占位符解析器：占位符 → 白名单产品卡。
 * 只认仓储中的 SKU —— 模型编造的编号解析为空并被剔除（防幻觉最后一闸）。
 */
@Capability(com.hiox.agent.finalize.PlaceholderResolver.class)
public final class ProductPlaceholderResolver implements PlaceholderResolver {

    private final ProductRepository repo;

    public ProductPlaceholderResolver(ProductRepository repo) {
        this.repo = repo;
    }

    @Override
    public String prefix() {
        return "产品";
    }

    @Override
    public Optional<Attachment> resolve(String id) {
        return repo.bySku(id).map(p ->
                Attachment.productCard(p.sku(), p.name(), p.imageUrl(), p.detailUrl(),
                        new java.util.LinkedHashMap<>(p.specs())));
    }
}
