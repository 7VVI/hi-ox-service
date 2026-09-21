package com.hiox.agent.session;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 会话状态 = 会话元数据 + <b>可重建的投影缓存</b>。
 *
 * <p>不变量：原始对话只存在于 {@code ContextArchive}（append-only，永不修改）；
 * 本类中的 {@code history}（热区投影）与 {@code rollingSummary}（检查点摘要镜像）
 * 每回合由 {@code ConversationMemory.restore} 从归档重建，属于派生视图，
 * <b>不参与持久化、不作为事实源</b>。压缩只改写投影，产出的是归档中的新版本检查点。</p>
 */
public final class SessionState {

    private final String id;
    private final String userId;
    private final String channel;
    private final SlotMemory slots = new SlotMemory();
    /** 热区投影：由归档重建，勿当持久原文。 */
    private final Deque<TurnSnapshot> history = new ArrayDeque<>();
    /** 检查点摘要的内存镜像：由归档最新检查点派生，勿当独立事实源。 */
    private String rollingSummary = "";
    private volatile ClarifyPending pendingClarify;
    /** 会话标题：首个 turn 后异步生成（LLM 优先，兜底为首条消息截断）。 */
    private volatile String title;
    /**
     * 可用技能目录消息（XML 包裹 Markdown）：会话首轮生成后固定不变，
     * 恒定插在 system 消息之后第一位；null 表示尚未生成。
     */
    private volatile String skillListing;

    public SessionState(String id, String userId, String channel) {
        this.id = id;
        this.userId = userId;
        this.channel = channel;
    }

    public String id() {
        return id;
    }

    public String userId() {
        return userId;
    }

    public String channel() {
        return channel;
    }

    public SlotMemory slots() {
        return slots;
    }

    public Deque<TurnSnapshot> history() {
        return history;
    }

    public String rollingSummary() {
        return rollingSummary;
    }

    public void setRollingSummary(String s) {
        this.rollingSummary = s == null ? "" : s;
    }

    public ClarifyPending pendingClarify() {
        return pendingClarify;
    }

    public void setPendingClarify(ClarifyPending p) {
        this.pendingClarify = p;
    }

    public String title() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String skillListing() {
        return skillListing;
    }

    public void setSkillListing(String skillListing) {
        this.skillListing = skillListing;
    }

    /** 追加一轮并维持容量上限；正文限长和旧轮记忆由上下文管理器处理。 */
    public void addTurn(String userText, String assistantText, long turnSeq) {
        addTurn(userText, assistantText, turnSeq, java.util.List.of());
    }

    /**
     * 追加一轮（含本轮注入消息），维持容量上限。
     *
     * @param injectedMessages 本轮发给模型的注入消息（会话状态 user 消息、检索证据
     *                         tool 消息等，按发送顺序）；持久化后重放时停留在原轮次
     *                         位置。展示路径勿使用。
     */
    public void addTurn(String userText, String assistantText, long turnSeq,
                        java.util.List<com.hiox.model.chat.AgentMessage> injectedMessages) {
        history.addLast(new TurnSnapshot(userText == null ? "" : userText,
                assistantText == null ? "" : assistantText, turnSeq, injectedMessages));
    }

    /**
     * 丢弃最后一轮问答（重新生成场景）：LLM 上下文不再包含该轮的问题与回答。
     * 历史为空返回 false。
     */
    public boolean dropLastTurn() {
        return history.pollLast() != null;
    }

}
