package com.hiox.storage.mysql.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hiox.storage.mysql.entity.ConversationEntity;
import com.hiox.storage.mysql.entity.ConversationHistoryEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * chat_conversation / chat_conversation_history 的 MyBatis-Plus Mapper。
 * busy 回合互斥与历史快照重建为铁律 SQL，标注化维护。
 */
public interface ConversationMapper extends BaseMapper<ConversationEntity> {

    @Update("""
            UPDATE chat_conversation SET busy = TRUE, busy_since = NOW(6)
            WHERE id = #{id}
              AND (busy = FALSE OR busy_since < DATE_SUB(NOW(6), INTERVAL #{stealAfterSeconds} SECOND))""")
    int markBusy(@Param("id") String id, @Param("stealAfterSeconds") long stealAfterSeconds);

    @Update("UPDATE chat_conversation SET busy = FALSE WHERE id = #{id}")
    int releaseBusy(@Param("id") String id);

    @Select("""
            SELECT user_preview AS userPreview,
                   assistant_digest AS assistantDigest,
                   turn_seq AS turnSeq,
                   injected_messages AS injectedMessagesJson
            FROM chat_conversation_history
            WHERE conversation_id = #{id}
            ORDER BY turn_seq DESC
            LIMIT #{limit}""")
    List<ConversationHistoryEntity> selectHistoryDesc(@Param("id") String id, @Param("limit") int limit);

    @Delete("DELETE FROM chat_conversation_history WHERE conversation_id = #{id}")
    int deleteHistory(@Param("id") String id);

    @Insert("""
            INSERT INTO chat_conversation_history(conversation_id, turn_seq, user_preview,
                                             assistant_digest, injected_messages)
            VALUES (#{conversationId}, #{turnSeq}, #{userPreview},
                    #{assistantDigest}, #{injectedMessagesJson})""")
    int insertHistory(ConversationHistoryEntity row);
}
