package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.RolloutEventEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** chat_rollout_event 事件流水 Mapper（append-only，SQL 全部在 XML）。 */
public interface RolloutEventMapper {

    /** 追加一条事件流水（seq 重复时忽略）。 */
    int append(RolloutEventEntity row);

    /** 拉取某会话 seq 大于 afterSeq 的事件（回放用，按 seq 升序）。 */
    List<RolloutEventEntity> selectAfter(@Param("id") String id, @Param("afterSeq") long afterSeq);

    /** 查询某会话当前最大事件 seq（无事件返回 0）。 */
    long tailSeq(@Param("id") String id);
}
