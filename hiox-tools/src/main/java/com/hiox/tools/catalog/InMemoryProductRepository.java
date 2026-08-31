package com.hiox.tools.catalog;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 内存产品目录（演示种子数据；生产接商品中台 DB）。 */
public final class InMemoryProductRepository implements ProductRepository {

    private final Map<String, Product> products = new ConcurrentHashMap<>();

    public InMemoryProductRepository seedDefaults() {
        put(new Product("P102", "航测无人机 HT-2000", "无人机",
                "/img/ht2000.svg", "https://shop.example.com/p/P102",
                Map.of("续航", "45min", "抗风", "5级", "载荷", "全画幅+五镜头")));
        put(new Product("P205", "RTK 接收机 R90", "GNSS",
                "/img/r90.svg", "https://shop.example.com/p/P205",
                Map.of("静态精度", "2.5mm+1ppm", "星系", "BDS/GPS/GLONASS/Galileo")));
        put(new Product("P310", "全站仪 TS-9", "测量仪器",
                "/img/ts9.svg", "https://shop.example.com/p/P310",
                Map.of("测角精度", "0.5\"", "测程", "3500m")));
        return this;
    }

    public void put(Product p) {
        products.put(p.sku(), p);
    }

    @Override
    public Optional<Product> bySku(String sku) {
        return Optional.ofNullable(products.get(sku));
    }

    @Override
    public List<Product> search(String keyword, int limit) {
        String k = keyword == null ? "" : keyword.trim();
        var out = new java.util.ArrayList<Product>();
        for (Product p : products.values()) {
            if (k.isEmpty()
                    || p.name().contains(k)
                    || p.category().contains(k)
                    || p.sku().equalsIgnoreCase(k)
                    || p.specs().values().stream().anyMatch(v -> v.contains(k))) {
                out.add(p);
            }
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }
}
