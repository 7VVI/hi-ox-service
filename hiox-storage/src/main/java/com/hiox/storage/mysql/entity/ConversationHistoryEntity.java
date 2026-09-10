package com.hiox.storage.mysql.entity;

import com.baomidou.mybatisplus.annotation.TableName;

/**
 * conversation_history 行实体（复合主键 conversation_id+turn_seq，
 * 仅用自定义 SQL 读写，不做 BaseMapper CRUD）。
 */
@TableName("chat_conversation_history")
public class ConversationHistoryEntity {

    private String conversationId;
    private Long turnSeq;
    private String userPreview;
    private String assistantDigest;
    /** 注入消息 JSON 文本（AgentMessage 数组）。 */
    private String injectedMessagesJson;

    public String getConversationId() { return conversationId; }
    public void setConversationId(String conversationId) { this.conversationId = conversationId; }
    public Long getTurnSeq() { return turnSeq; }
    public void setTurnSeq(Long turnSeq) { this.turnSeq = turnSeq; }
    public String getUserPreview() { return userPreview; }
    public void setUserPreview(String userPreview) { this.userPreview = userPreview; }
    public String getAssistantDigest() { return assistantDigest; }
    public void setAssistantDigest(String assistantDigest) { this.assistantDigest = assistantDigest; }
    public String getInjectedMessagesJson() { return injectedMessagesJson; }
    public void setInjectedMessagesJson(String injectedMessagesJson) { this.injectedMessagesJson = injectedMessagesJson; }
}
