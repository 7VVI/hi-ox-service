// PROBE_MARKER_20260904
package com.hiox.storage.mysql;

import com.hiox.common.Json;
import com.hiox.storage.mysql.entity.ProductEntity;
import com.hiox.storage.mysql.mapper.ProductMapper;
import com.hiox.storage.mysql.entity.SupportDocEntity;
import com.hiox.storage.mysql.mapper.SupportDocMapper;
import com.hiox.tools.catalog.ProductRepository;
import com.hiox.tools.docs.SupportDocRepository;
import com.fasterxml.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 产品目录与支持文档的 MySQL 仓储实现（MyBatis-Plus Mapper；卡片白名单数据源入库持久化）。 */
public final class MySqlCatalogRepositories {

    private MySqlCatalogRepositories() {
    }

    // ------------------------------------------------------------ products

    public static final class Products implements ProductRepository {

        private static final Product[] DEMO = {
                new Product("P102", "航测无人机 HT-2000", "无人机",
                        "/img/ht2000.svg", "https://shop.example.com/p/P102",
                        Map.of("续航", "45min", "抗风", "5级")),
                new Product("P205", "RTK 接收机 R90", "GNSS",
                        "/img/r90.svg", "https://shop.example.com/p/P205",
                        Map.of("静态精度", "2.5mm+1ppm"))
        };

        private final ProductMapper products;

        public Products(ProductMapper products) {
            this.products = products;
            ensureSeed();
        }

        /** 首启播种演示 SKU（幂等；ON CONFLICT 保留运营侧改动）。 */
        void ensureSeed() {
            for (Product p : DEMO) {
                var e = new ProductEntity();
                e.setSku(p.sku());
                e.setName(p.name());
                e.setCategory(p.category());
                var specs = Json.MAPPER.createObjectNode();
                p.specs().forEach(specs::put);
                e.setSpecs(Json.toJson(specs));
                e.setImageUrl(p.imageUrl());
                e.setDetailUrl(p.detailUrl());
                products.insertIgnoreConflict(e);
            }
        }

        @Override
        public Optional<Product> bySku(String sku) {
            ProductEntity e = products.selectOnSaleBySku(sku);
            return e == null ? Optional.empty() : Optional.of(toProductDomain(e));
        }

        @Override
        public List<Product> search(String keyword, int limit) {
            return products.searchOnSale(keyword == null ? "" : keyword.trim(),
                    Math.max(1, limit)).stream().map(Products::toProductDomain).toList();
        }

        private static Product toProductDomain(ProductEntity e) {
            LinkedHashMap<String, String> specs = new LinkedHashMap<>();
            try {
                Json.MAPPER.readValue(e.getSpecs(),
                        new TypeReference<Map<String, Object>>() {})
                        .forEach((k, v) -> specs.put(k, String.valueOf(v)));
            } catch (Exception ignoreJsonBroken) {
                // 规格列损坏视为空，主字段仍可返回
            }
            return new Product(e.getSku(), e.getName(), e.getCategory(),
                    e.getImageUrl(), e.getDetailUrl(), specs);
        }
    }

    // ------------------------------------------------------------ support docs

    public static final class Docs implements SupportDocRepository {

        private final SupportDocMapper docs;

        public Docs(SupportDocMapper docs) {
            this.docs = docs;
        }

        @Override
        public Optional<SupportDoc> byId(String docId) {
            SupportDocEntity e = docs.selectPublishedById(docId);
            return e == null ? Optional.empty() : Optional.of(toDomain(e));
        }

        @Override
        public List<SupportDoc> search(String keyword, int limit) {
            return docs.searchPublished(keyword == null ? "" : keyword.trim(),
                    Math.max(1, limit)).stream().map(Docs::toDomain).toList();
        }

        private static SupportDoc toDomain(SupportDocEntity e) {
            return new SupportDoc(e.getDocId(), e.getTitle(),
                    SupportDoc.DocType.valueOf(e.getDocType()),
                    e.getVersion(), e.getDownloadUrl(), e.getFormat(), e.getSizeLabel());
        }
    }
}
