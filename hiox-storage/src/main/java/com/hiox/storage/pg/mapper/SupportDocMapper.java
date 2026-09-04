package com.hiox.storage.pg.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hiox.storage.pg.entity.SupportDocEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** support_doc 白名单文档 Mapper（BaseMapper 通用 CRUD + 检索定制）。 */
public interface SupportDocMapper extends BaseMapper<SupportDocEntity> {

    @Select("""
            SELECT doc_id AS docId, product_sku AS productSku, title AS title,
                   doc_type AS docType, version AS version, format AS format,
                   size_label AS sizeLabel, oss_key AS ossKey,
                   download_url AS downloadUrl, status
            FROM support_doc WHERE doc_id = #{docId} AND status = 'PUBLISHED'""")
    SupportDocEntity selectPublishedById(@Param("docId") String docId);

    @Select("""
            SELECT doc_id AS docId, product_sku AS productSku, title AS title,
                   doc_type AS docType, version AS version, format AS format,
                   size_label AS sizeLabel, oss_key AS ossKey,
                   download_url AS downloadUrl, status
            FROM support_doc
            WHERE status = 'PUBLISHED'
              AND (#{keyword} = '' OR title ILIKE '%' || #{keyword} || '%')
            ORDER BY doc_id
            LIMIT #{limit}""")
    List<SupportDocEntity> searchPublished(@Param("keyword") String keyword, @Param("limit") int limit);
}
