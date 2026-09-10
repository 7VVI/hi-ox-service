package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.ModelConfigEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 模型配置 Mapper（后台模型管理，热生效）。SQL 全部在 XML：
 * resources/mapper/ModelConfigMapper.xml
 */
public interface ModelConfigMapper {

    List<ModelConfigEntity> selectByType(@Param("configType") String configType);

    ModelConfigEntity selectById(@Param("id") String id);

    /** 按类型+名称查一条（EMBED 模型按名称路由）。 */
    ModelConfigEntity selectByTypeName(@Param("configType") String configType, @Param("name") String name);

    int insert(ModelConfigEntity config);

    int update(ModelConfigEntity config);

    int delete(@Param("id") String id);

    /** 启停切换（启用的才参与模型链构建）。 */
    int updateEnabled(@Param("id") String id, @Param("enabled") boolean enabled);
}
