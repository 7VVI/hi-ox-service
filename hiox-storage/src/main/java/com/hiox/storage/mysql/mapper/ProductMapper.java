package com.hiox.storage.mysql.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hiox.storage.mysql.entity.ProductEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** catalog_product 白名单目录 Mapper（BaseMapper 通用 CRUD + 检索定制，SQL 全部在 XML）。 */
public interface ProductMapper extends BaseMapper<ProductEntity> {

    /** 按 SKU 查在售产品；不存在或已下架返回 null。 */
    ProductEntity selectOnSaleBySku(@Param("sku") String sku);

    /** 关键词模糊搜索在售产品（命中名称/类目/规格/SKU；空关键词返回全部，按 SKU 排序限 limit 条）。 */
    List<ProductEntity> searchOnSale(@Param("keyword") String keyword, @Param("limit") int limit);

    /** 首启播种演示 SKU（幂等；SKU 已存在时跳过，保留运营侧改动）。 */
    int insertIgnoreConflict(ProductEntity p);
}
