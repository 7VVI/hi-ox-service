package com.hiox.storage.mysql.mapper;

import com.hiox.storage.mysql.entity.TurnSpanEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * chat_turn_span 追踪 Mapper（SQL 全部在 resources/mapper/TurnSpanMapper.xml）。
 * 写入为整棵 Turn Span 树的批量插入（收尾一次性落库）；读取按会话+轮次还原树。
 */
public interface TurnSpanMapper {

    /** 批量插入一个 Turn 的全部 Span（父子关系由 parent_span_id 表达）。 */
    int insertSpans(@Param("rows") List<TurnSpanEntity> rows);

    /** 某会话全部 Span（按轮次、创建时间升序），后台追踪视图按 turn_seq 分组还原树。 */
    List<TurnSpanEntity> selectByConversation(@Param("conversationId") String conversationId);

    /** 删除某会话的全部 Span（会话级联删除兜底；FK 已带 ON DELETE CASCADE）。 */
    int deleteByConversation(@Param("conversationId") String conversationId);
}
