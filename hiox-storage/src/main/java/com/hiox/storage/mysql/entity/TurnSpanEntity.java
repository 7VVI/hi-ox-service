package com.hiox.storage.mysql.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * chat_turn_span 行实体：Turn 内单个 Step 的可观测投影（Span 树节点）。
 */
@TableName("chat_turn_span")
public class TurnSpanEntity {

    @TableId("span_id")
    private String spanId;
    @TableField("conversation_id")
    private String conversationId;
    @TableField("turn_seq")
    private Long turnSeq;
    @TableField("parent_span_id")
    private String parentSpanId;
    private String name;
    private String kind;
    @TableField("duration_ms")
    private Long durationMs;
    private String status;
    private String meta;
    @TableField("created_at")
    private LocalDateTime createdAt;

    public String getSpanId() { return spanId; }
    public void setSpanId(String spanId) { this.spanId = spanId; }
    public String getConversationId() { return conversationId; }
    public void setConversationId(String conversationId) { this.conversationId = conversationId; }
    public Long getTurnSeq() { return turnSeq; }
    public void setTurnSeq(Long turnSeq) { this.turnSeq = turnSeq; }
    public String getParentSpanId() { return parentSpanId; }
    public void setParentSpanId(String parentSpanId) { this.parentSpanId = parentSpanId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }
    public Long getDurationMs() { return durationMs; }
    public void setDurationMs(Long durationMs) { this.durationMs = durationMs; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getMeta() { return meta; }
    public void setMeta(String meta) { this.meta = meta; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
