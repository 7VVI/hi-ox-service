package com.hiox.storage.mysql.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hiox.storage.mysql.entity.ConversationEntity;
import com.hiox.storage.mysql.entity.ConversationHistoryEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * chat_conversation / chat_conversation_history 的 MyBatis-Plus Mapper。
 * busy 回合互斥与历史快照重建为铁律 SQL，全部维护在 resources/mapper/ConversationMapper.xml。
 */
public interface ConversationMapper extends BaseMapper<ConversationEntity> {

    /** 抢占回合互斥锁：会话未被占用或占用超过 stealAfterSeconds 秒时置 busy=TRUE；返回 1 表示抢到，0 表示仍被占用。 */
    int markBusy(@Param("id") String id, @Param("stealAfterSeconds") long stealAfterSeconds);

    /** 释放会话 busy 互斥锁（回合正常结束或异常清理时调用）。 */
    int releaseBusy(@Param("id") String id);

    /** 仅更新会话标题（异步标题线程轻量更新，不重写历史快照）。 */
    int updateTitle(@Param("id") String id, @Param("title") String title);

    /** 按轮次倒序取最近 limit 条历史快照（拼接上下文用）。 */
    List<ConversationHistoryEntity> selectHistoryDesc(@Param("id") String id, @Param("limit") int limit);

    /** 删除某会话的全部历史快照（会话级联删除时调用）。 */
    int deleteHistory(@Param("id") String id);

    /** 追加一条会话轮次历史快照。 */
    int insertHistory(ConversationHistoryEntity row);
}
