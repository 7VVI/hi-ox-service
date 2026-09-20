package com.hiox.storage.mysql.mapper;

import com.hiox.agent.context.archive.ContextArchive.Checkpoint;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 独立归档表，SQL 全部在 ContextArchiveMapper.xml。 */
public interface ContextArchiveMapper {
    /** 原文表行，字段与显式 constructor resultMap 对齐。 */
    record TurnRow(
            /* 会话内原文序号。 */ long turnSeq,
            /* 用户完整原文。 */ String user,
            /* 助手完整原文。 */ String assistant,
            /* 工具等完整消息 JSON。 */ String messagesJson,
            /* 是否仍参与当前会话检索。 */ boolean active) { }

    void createHeadTable();
    void createTurnTable();
    void createCheckpointTable();

    int ensureHead(@Param("sessionId") String sessionId);
    String lockHead(@Param("sessionId") String sessionId);

    TurnRow selectTurn(@Param("sessionId") String sessionId, @Param("turnSeq") long turnSeq);
    List<TurnRow> readTurns(@Param("sessionId") String sessionId,
                          @Param("afterTurnSeq") long afterTurnSeq, @Param("limit") int limit);
    int insertTurn(@Param("sessionId") String sessionId, @Param("turn") TurnRow turn);
    int supersedeTurn(@Param("sessionId") String sessionId, @Param("turnSeq") long turnSeq);

    List<Checkpoint> recentCheckpoints(@Param("sessionId") String sessionId);
    List<Checkpoint> lockCheckpoints(@Param("sessionId") String sessionId);
    int insertCheckpoint(@Param("sessionId") String sessionId, @Param("checkpoint") Checkpoint checkpoint);
    int pruneCheckpoints(@Param("sessionId") String sessionId, @Param("oldestVersion") long oldestVersion);
}
