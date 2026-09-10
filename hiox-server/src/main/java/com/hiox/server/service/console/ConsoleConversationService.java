package com.hiox.server.service.console;

import com.hiox.common.response.PageResult;
import com.hiox.storage.mysql.vo.ConversationDetailVO;
import com.hiox.storage.mysql.vo.ConversationRowVO;
import com.hiox.storage.mysql.vo.EventReplayVO;

import java.util.List;

/** 对话审计服务。 */
public interface ConsoleConversationService {

    /** 会话分页（query 模糊匹配 ID/标题/用户；startDate/endDate 为 YYYY-MM-DD 创建时间范围，空串表示不限）。 */
    PageResult<ConversationRowVO> page(String query, String startDate, String endDate, int page, int size);

    /** 会话审计详情（全部轮次）。 */
    ConversationDetailVO detail(String conversationId);

    /** 删除会话及其持久化记录。 */
    void delete(String conversationId);

    /** Turn Step/Span 追踪：某会话全部 Span（按轮次升序，前端按 turn_seq 分组还原树；DB 不可用返回空列表）。 */
    List<com.hiox.storage.mysql.vo.TurnSpanVO> spans(String conversationId);

    /** 事件回放（rollout，按 afterSeq 重放，最多 limit 条）。 */
    EventReplayVO replayEvents(String conversationId, long afterSeq, int limit);
}
