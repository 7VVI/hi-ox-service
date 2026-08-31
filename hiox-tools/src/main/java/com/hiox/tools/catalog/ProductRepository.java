package com.hiox.tools.catalog;

import java.util.List;
import java.util.Optional;

/** 产品目录仓储端口（R1 产品卡片的数据源白名单）。 */
public interface ProductRepository {

    Optional<Product> bySku(String sku);

    /** 关键词粗筛：名称/类别/参数包含匹配。 */
    List<Product> search(String keyword, int limit);

    record Product(String sku, String name, String category,
                   String imageUrl, String detailUrl,
                   java.util.Map<String, String> specs) {
    }
}
