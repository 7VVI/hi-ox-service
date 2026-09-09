package com.hiox.storage.mysql.mapper;

import org.apache.ibatis.annotations.Param;

/**
 * 点赞点踩反馈写入 Mapper（聊天热路径：单条幂等插入，与后台大查询 Mapper 隔离）。
 * SQL 全部在 resources/mapper/FeedbackMapper.xml（列别名 = VO 分量）。
 */
public interface FeedbackMapper {

    /** 一轮一评：唯一键 (conversation_id, turn_seq) 冲突时原样保留首条（first-wins，幂等）。 */
    int insertFirstWins(@Param("feedbackId") long feedbackId,
                        @Param("conversationId") String conversationId,
                        @Param("turnSeq") long turnSeq,
                        @Param("turnId") String turnId,
                        @Param("rating") String rating);

    /** 会话存在性轻量校验（防幽灵反馈落库）。 */
    int countConversation(@Param("id") String id);
}