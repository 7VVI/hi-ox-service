package com.hiox.storage.mysql.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * conversation 表实体（MyBatis-Plus）。
 * JSON 列（slot_memory/pending_clarify）以 String 承载 JSON 文本：
 * MySQL JSON 列直接接受 JSON 文本（驱动直接绑定，无需额外连接参数）。
 * busy/busy_since/created_at/last_active_at 由 SQL 侧维护，不映射。
 */
@TableName("chat_conversation")
public class ConversationEntity {

    @TableId
    private String id;
    private String userId;
    private String channel;
    private String title;
    private String skillListing;
    private String rollingSummary = "";
    /** JSON 文本；ALWAYS 策略保证澄清结束时能写回 null 清空挂起状态。 */
    @TableField(value = "slot_memory", updateStrategy = FieldStrategy.ALWAYS)
    private String slotMemory = "{}";
    @TableField(value = "pending_clarify", updateStrategy = FieldStrategy.ALWAYS)
    private String pendingClarify;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }
    public String getChannel() { return channel; }
    public void setChannel(String channel) { this.channel = channel; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getSkillListing() { return skillListing; }
    public void setSkillListing(String skillListing) { this.skillListing = skillListing; }
    public String getRollingSummary() { return rollingSummary; }
    public void setRollingSummary(String rollingSummary) { this.rollingSummary = rollingSummary; }
    public String getSlotMemory() { return slotMemory; }
    public void setSlotMemory(String slotMemory) { this.slotMemory = slotMemory; }
    public String getPendingClarify() { return pendingClarify; }
    public void setPendingClarify(String pendingClarify) { this.pendingClarify = pendingClarify; }
}
