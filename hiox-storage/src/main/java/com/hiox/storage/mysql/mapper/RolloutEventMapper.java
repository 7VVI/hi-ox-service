package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.RolloutEventEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** chat_rollout_event 事件流水 Mapper（append-only）。 */
public interface RolloutEventMapper {

    @Insert("""
            INSERT IGNORE INTO chat_rollout_event(conversation_id, seq, ts, event_type, payload)
            VALUES (#{conversationId}, #{seq}, #{ts}, #{eventType}, #{payload})""")
    int append(RolloutEventEntity row);

    @Select("""
            SELECT conversation_id AS conversationId, seq AS seq, ts AS ts,
                   event_type AS eventType, payload AS payload
            FROM chat_rollout_event
            WHERE conversation_id = #{id} AND seq > #{afterSeq}
            ORDER BY seq ASC""")
    List<RolloutEventEntity> selectAfter(@Param("id") String id, @Param("afterSeq") long afterSeq);

    @Select("SELECT COALESCE(MAX(seq), 0) FROM chat_rollout_event WHERE conversation_id = #{id}")
    long tailSeq(@Param("id") String id);
}
