package com.hiox.storage.pg;

import com.hiox.common.Json;
import com.hiox.tools.catalog.ProductRepository;
import com.hiox.tools.docs.SupportDocRepository;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 产品目录与支持文档的 PostgreSQL 仓储实现（卡片白名单数据源入库持久化）。 */
public final class PgCatalogRepositories {

    private PgCatalogRepositories() {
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

        private final PgDatabase db;

        public Products(PgDatabase db) {
            this.db = db;
            ensureSeed();
        }

        /** 首启播种演示 SKU（幂等；ON CONFLICT 保留运营侧改动）。 */
        void ensureSeed() {
            for (Product p : DEMO) {
                try (var c = db.conn();
                     var ps = c.prepareStatement("""
                             INSERT INTO product(sku,name,category,specs,image_url,detail_url)
                             VALUES (?,?,?,?,?,?)
                             ON CONFLICT (sku) DO NOTHING""")) {
                    ps.setString(1, p.sku());
                    ps.setString(2, p.name());
                    ps.setString(3, p.category());
                    var specs = Json.MAPPER.createObjectNode();
                    p.specs().forEach(specs::put);
                    ps.setString(4, Json.toJson(specs));
                    ps.setString(5, p.imageUrl());
                    ps.setString(6, p.detailUrl());
                    ps.executeUpdate();
                } catch (SQLException e) {
                    // 播种失败不影响服务（比如表尚未建好）
                }
            }
        }

        @Override
        public Optional<Product> bySku(String sku) {
            try (var c = db.conn();
                 var ps = c.prepareStatement("""
                         SELECT sku,name,category,specs,image_url,detail_url
                         FROM product WHERE sku=? AND status='ONSALE'""")) {
                ps.setString(1, sku);
                try (var rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.empty();
                }
            } catch (SQLException e) {
                return Optional.empty();
            }
        }

        @Override
        public List<Product> search(String keyword, int limit) {
            String k = keyword == null ? "" : keyword.trim();
            String sql = """
                    SELECT sku,name,category,specs,image_url,detail_url FROM product
                    WHERE status='ONSALE'
                      AND (?='' OR name ILIKE '%'||?||'%' OR category ILIKE '%'||?||'%'
                           OR specs::text ILIKE '%'||?||'%' OR sku ILIKE ?)
                    ORDER BY sku LIMIT ?""";
            var out = new ArrayList<Product>();
            try (var c = db.conn(); var ps = c.prepareStatement(sql)) {
                ps.setString(1, k);
                ps.setString(2, k);
                ps.setString(3, k);
                ps.setString(4, k);
                ps.setString(5, "%" + k + "%");
                ps.setInt(6, Math.max(1, limit));
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) out.add(map(rs));
                }
            } catch (SQLException ignored) {
            }
            return out;
        }

        private static Product map(java.sql.ResultSet rs) throws SQLException {
            LinkedHashMap<String, String> specs = new LinkedHashMap<>();
            try {
                Json.MAPPER.readValue(rs.getString("specs"),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {})
                        .forEach((k, v) -> specs.put(k, String.valueOf(v)));
            } catch (Exception ignoreJsonBroken) {
                // 规格列损坏视为空，主字段仍可返回
            }
            return new Product(rs.getString("sku"), rs.getString("name"), rs.getString("category"),
                    rs.getString("image_url"), rs.getString("detail_url"), specs);
        }
    }

    // ------------------------------------------------------------ support docs

    public static final class Docs implements SupportDocRepository {

        private final PgDatabase db;

        public Docs(PgDatabase db) {
            this.db = db;
        }

        @Override
        public Optional<SupportDoc> byId(String docId) {
            try (var c = db.conn();
                 var ps = c.prepareStatement("""
                         SELECT doc_id,title,doc_type,version,format,size_label,download_url
                         FROM support_doc WHERE doc_id=? AND status='PUBLISHED'""")) {
                ps.setString(1, docId);
                try (var rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.empty();
                }
            } catch (SQLException e) {
                return Optional.empty();
            }
        }

        @Override
        public List<SupportDoc> search(String keyword, int limit) {
            String k = keyword == null ? "" : keyword.trim();
            var out = new ArrayList<SupportDoc>();
            try (var c = db.conn();
                 var ps = c.prepareStatement("""
                         SELECT doc_id,title,doc_type,version,format,size_label,download_url
                         FROM support_doc WHERE status='PUBLISHED'
                           AND (?='' OR title ILIKE '%'||?||'%')
                         ORDER BY doc_id LIMIT ?""")) {
                ps.setString(1, k);
                ps.setString(2, k);
                ps.setInt(3, Math.max(1, limit));
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) out.add(map(rs));
                }
            } catch (SQLException ignored) {
            }
            return out;
        }

        private static SupportDoc map(java.sql.ResultSet rs) throws SQLException {
            return new SupportDoc(rs.getString("doc_id"), rs.getString("title"),
                    SupportDoc.DocType.valueOf(rs.getString("doc_type")),
                    rs.getString("version"), rs.getString("download_url"),
                    rs.getString("format"), rs.getString("size_label"));
        }
    }
}
