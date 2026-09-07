package com.hiox.storage.mysql.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hiox.storage.mysql.entity.ProductEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** catalog_product 白名单目录 Mapper（BaseMapper 通用 CRUD + 检索定制）。 */
public interface ProductMapper extends BaseMapper<ProductEntity> {

    @Select("""
            SELECT sku, name, category, specs AS specs, image_url, detail_url, status
            FROM catalog_product WHERE sku = #{sku} AND status = 'ONSALE'""")
    ProductEntity selectOnSaleBySku(@Param("sku") String sku);

    @Select("""
            SELECT sku, name, category, specs AS specs, image_url, detail_url, status
            FROM catalog_product
            WHERE status = 'ONSALE'
              AND (#{keyword} = '' OR name LIKE CONCAT('%', #{keyword}, '%')
                   OR category LIKE CONCAT('%', #{keyword}, '%')
                   OR specs LIKE CONCAT('%', #{keyword}, '%')
                   OR sku LIKE CONCAT('%', #{keyword}, '%'))
            ORDER BY sku
            LIMIT #{limit}""")
    List<ProductEntity> searchOnSale(@Param("keyword") String keyword, @Param("limit") int limit);

    /** 首启播种演示 SKU（幂等；保留运营侧改动）。 */
    @Insert("""
            INSERT IGNORE INTO catalog_product(sku, name, category, specs, image_url, detail_url)
            VALUES (#{sku}, #{name}, #{category}, #{specs}, #{imageUrl}, #{detailUrl})""")
    int insertIgnoreConflict(ProductEntity p);
}
