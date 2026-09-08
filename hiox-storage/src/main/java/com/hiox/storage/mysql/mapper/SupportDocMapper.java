package com.hiox.storage.mysql.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hiox.storage.mysql.entity.SupportDocEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** catalog_support_doc 白名单文档 Mapper（BaseMapper 通用 CRUD + 检索定制，SQL 全部在 XML）。 */
public interface SupportDocMapper extends BaseMapper<SupportDocEntity> {

    /** 按 docId 查已发布的支持文档；不存在或未发布返回 null。 */
    SupportDocEntity selectPublishedById(@Param("docId") String docId);

    /** 按标题关键词搜索已发布文档（空关键词返回全部，按 docId 排序限 limit 条）。 */
    List<SupportDocEntity> searchPublished(@Param("keyword") String keyword, @Param("limit") int limit);
}
