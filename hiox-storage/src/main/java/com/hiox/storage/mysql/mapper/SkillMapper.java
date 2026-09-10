package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.SkillEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** sys_skill 元信息 Mapper（SQL 全部在 resources/mapper/SkillMapper.xml）。 */
public interface SkillMapper {

    /** 全部元信息（按名称升序）。 */
    List<SkillEntity> selectAll();

    /** 按名称查（技能名唯一）；不存在返回 null。 */
    SkillEntity selectByName(@Param("name") String name);

    /** 插入元信息（新技能，默认启用）。 */
    int insert(SkillEntity row);

    /** 按名称同步磁盘侧字段（描述/目录/正文快照/文件数），不动 enabled 与审计。 */
    int syncFromDisk(SkillEntity row);

    /** 启停切换。 */
    int updateEnabled(@Param("name") String name, @Param("enabled") boolean enabled);

    /** 删除不再存在磁盘上的技能元信息（技能目录被移除时同步清理）。 */
    int deleteByNames(@Param("names") List<String> names);
}
