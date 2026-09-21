package com.hiox.storage.mysql.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hiox.storage.mysql.entity.ConversationEntity;
import org.apache.ibatis.annotations.Param;

/**
 * chat_conversation 的 MyBatis-Plus Mapper（仅会话元数据）。
 * 原始对话与摘要的事实源是 chat_context_turn / chat_context_checkpoint，不在此读写。
 * busy 回合互斥为铁律 SQL，维护在 resources/mapper/ConversationMapper.xml。
 */
public interface ConversationMapper extends BaseMapper<ConversationEntity> {

    /** 抢占回合互斥锁：会话未被占用或占用超过 stealAfterSeconds 秒时置 busy=TRUE；返回 1 表示抢到，0 表示仍被占用。 */
    int markBusy(@Param("id") String id, @Param("stealAfterSeconds") long stealAfterSeconds);

    /** 释放会话 busy 互斥锁（回合正常结束或异常清理时调用）。 */
    int releaseBusy(@Param("id") String id);

    /** 仅更新会话标题（异步标题线程轻量更新，不触碰其他元数据）。 */
    int updateTitle(@Param("id") String id, @Param("title") String title);
}
