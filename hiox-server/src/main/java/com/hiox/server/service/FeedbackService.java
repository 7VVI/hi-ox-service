package com.hiox.server.service;

import com.hiox.server.api.common.ConsoleException;
import com.hiox.storage.mysql.leaf.LeafIdGenerator;
import com.hiox.storage.mysql.mapper.FeedbackMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 点赞点踩反馈（best-effort 写入）：
 * <ul>
 *   <li>参数/会话校验失败抛 {@link ConsoleException}（由 api 层全局处理器映射 400/404）；</li>
 *   <li>DB 故障静默记日志——反馈是评测增强数据，允许丢失，绝不反噬聊天主链路；</li>
 *   <li>幂等由唯一键 (conversation_id, turn_seq) 兜底：同一轮只落首条（first-wins）。</li>
 * </ul>
 */
@Service
public class FeedbackService {

    private static final Logger log = LoggerFactory.getLogger(FeedbackService.class);

    private final FeedbackMapper feedbackMapper;
    private final LeafIdGenerator leaf;

    public FeedbackService(FeedbackMapper feedbackMapper, LeafIdGenerator leaf) {
        this.feedbackMapper = feedbackMapper;
        this.leaf = leaf;
    }

    /** 记录一轮评价；重复提交同一轮次静默保留首条。 */
    public void record(String conversationId, String rating, Long turnSeq, String turnId) {
        if (conversationId == null || conversationId.isBlank()) {
            throw ConsoleException.notFound("会话");
        }
        if (!"good".equals(rating) && !"bad".equals(rating)) {
            throw new ConsoleException("rating 仅支持 good/bad");
        }
        if (turnSeq == null || turnSeq <= 0) {
            throw new ConsoleException("turnSeq 无效");
        }
        try {
            if (feedbackMapper.countConversation(conversationId) <= 0) {
                throw ConsoleException.notFound("会话");
            }
            long feedbackId = leaf.nextId("ops_feedback");
            feedbackMapper.insertFirstWins(feedbackId, conversationId, turnSeq, turnId, rating);
        } catch (ConsoleException clientError) {
            throw clientError;
        } catch (Exception dbDown) {
            log.warn("[feedback] 反馈写入失败 conversation={} turnSeq={} rating={}: {}",
                    conversationId, turnSeq, rating, dbDown.toString());
        }
    }
}