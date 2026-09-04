package com.hiox.storage.pg.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hiox.storage.pg.entity.ProductEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** product 白名单目录 Mapper（BaseMapper 通用 CRUD + 检索定制）。 */
public interface ProductMapper extends BaseMapper<ProductEntity> {

    @Select("""
            SELECT sku, name, category, specs::text AS specs, image_url, detail_url, status
            FROM product WHERE sku = #{sku} AND status = 'ONSALE'""")
    ProductEntity selectOnSaleBySku(@Param("sku") String sku);

    @Select("""
            SELECT sku, name, category, specs::text AS specs, image_url, detail_url, status
            FROM product
            WHERE status = 'ONSALE'
              AND (#{keyword} = '' OR name ILIKE '%' || #{keyword} || '%'
                   OR category ILIKE '%' || #{keyword} || '%'
                   OR specs::text ILIKE '%' || #{keyword} || '%'
                   OR sku ILIKE '%' || #{keyword} || '%')
            ORDER BY sku
            LIMIT #{limit}""")
    List<ProductEntity> searchOnSale(@Param("keyword") String keyword, @Param("limit") int limit);

    /** 首启播种演示 SKU（幂等；保留运营侧改动）。 */
    @Insert("""
            INSERT INTO product(sku, name, category, specs, image_url, detail_url)
            VALUES (#{sku}, #{name}, #{category}, #{specs}::jsonb, #{imageUrl}, #{detailUrl})
            ON CONFLICT (sku) DO NOTHING""")
    int insertIgnoreConflict(ProductEntity p);
}
