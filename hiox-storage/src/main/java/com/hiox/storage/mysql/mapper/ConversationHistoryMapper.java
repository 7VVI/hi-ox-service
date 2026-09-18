package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.ConversationHistoryEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** chat_conversation_history 历史快照 Mapper（复合主键，自定义 SQL 全部在 resources/mapper/*.xml）。 */
public interface ConversationHistoryMapper {

    int countShortTextColumns();

    void expandHistoryTextColumns();

    /** 近期历史快照（新→旧），injected_messages 以 JSON 文本返回。 */
    List<ConversationHistoryEntity> selectHistoryDesc(@Param("id") String id,
                                                      @Param("limit") int limit);

    /** 删除某会话的全部历史快照（会话级联删除时调用）。 */
    int deleteHistory(@Param("id") String id);

    /** 追加一条历史轮次快照。 */
    int insertHistory(ConversationHistoryEntity row);
}
