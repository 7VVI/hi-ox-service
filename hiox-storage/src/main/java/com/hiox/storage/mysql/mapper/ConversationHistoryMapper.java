package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.ConversationHistoryEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** chat_conversation_history 历史快照 Mapper（复合主键，自定义 SQL）。 */
public interface ConversationHistoryMapper {

    /** 近期历史快照（新→旧），injected_messages 以 JSON 文本返回。 */
    @Select("""
            SELECT user_preview   AS userPreview,
                   assistant_digest AS assistantDigest,
                   turn_seq       AS turnSeq,
                   injected_messages AS injectedMessagesJson
            FROM chat_conversation_history
            WHERE conversation_id = #{id}
            ORDER BY turn_seq DESC
            LIMIT #{limit}""")
    List<ConversationHistoryEntity> selectHistoryDesc(@Param("id") String id,
                                                      @Param("limit") int limit);

    @Delete("DELETE FROM chat_conversation_history WHERE conversation_id = #{id}")
    int deleteHistory(@Param("id") String id);

    @Insert("""
            INSERT INTO chat_conversation_history(conversation_id, turn_seq, user_preview,
                                             assistant_digest, injected_messages)
            VALUES (#{conversationId}, #{turnSeq}, #{userPreview},
                    #{assistantDigest}, #{injectedMessagesJson})""")
    int insertHistory(ConversationHistoryEntity row);
}
