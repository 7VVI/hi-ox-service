package com.hiox.server.service;

/**
 * 点赞点踩反馈服务接口（best-effort 写入）：
 * <ul>
 *   <li>参数/会话校验失败抛 ConsoleException（由 api 层全局处理器映射 400/404）；</li>
 *   <li>DB 故障静默记日志——反馈是评测增强数据，允许丢失，绝不反噬聊天主链路；</li>
 *   <li>幂等由唯一键 (conversation_id, turn_seq) 兜底：同一轮只落首条（first-wins）。</li>
 * </ul>
 */
public interface FeedbackService {

    /** 记录一轮评价；重复提交同一轮次静默保留首条。 */
    void record(String conversationId, String rating, Long turnSeq, String turnId);
}
