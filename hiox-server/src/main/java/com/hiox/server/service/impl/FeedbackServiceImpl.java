package com.hiox.server.service.impl;

import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.service.FeedbackService;
import com.hiox.storage.mysql.leaf.LeafIdGenerator;
import com.hiox.storage.mysql.mapper.FeedbackMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 点赞点踩反馈服务实现。
 */
@Service
public class FeedbackServiceImpl implements FeedbackService {

    private static final Logger log = LoggerFactory.getLogger(FeedbackServiceImpl.class);

    private final FeedbackMapper feedbackMapper;
    private final LeafIdGenerator leaf;

    public FeedbackServiceImpl(FeedbackMapper feedbackMapper, LeafIdGenerator leaf) {
        this.feedbackMapper = feedbackMapper;
        this.leaf = leaf;
    }

    @Override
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
