package com.hiox.storage.mysql.entity;

import com.baomidou.mybatisplus.annotation.TableName;

import java.time.Instant;

/**
 * rollout_event 行实体（复合主键 conversation_id+seq，
 * 仅用自定义 SQL 读写；payload 以 JSON 文本承载 JSON 列）。
 */
@TableName("chat_rollout_event")
public class RolloutEventEntity {

    private String conversationId;
    private Long seq;
    private Instant ts;
    private String eventType;
    private String payload;

    public String getConversationId() { return conversationId; }
    public void setConversationId(String conversationId) { this.conversationId = conversationId; }
    public Long getSeq() { return seq; }
    public void setSeq(Long seq) { this.seq = seq; }
    public Instant getTs() { return ts; }
    public void setTs(Instant ts) { this.ts = ts; }
    public String getEventType() { return eventType; }
    public void setEventType(String eventType) { this.eventType = eventType; }
    public String getPayload() { return payload; }
    public void setPayload(String payload) { this.payload = payload; }
}
