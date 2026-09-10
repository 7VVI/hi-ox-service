package com.hiox.agent.session;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 会话状态。单实例内直接持有可变对象（零拷贝）；
 * 多实例部署时由仓储实现替换为 Redis 序列化版（接口不变）。
 */
public final class SessionState {

    /** 历史快照上限：超出后最老的条目被丢弃（配合 rollingSummary 使用）。 */
    public static final int MAX_HISTORY = 12;

    private final String id;
    private final String userId;
    private final String channel;
    private final SlotMemory slots = new SlotMemory();
    private final Deque<TurnSnapshot> history = new ArrayDeque<>();
    /** LLM 摘要压缩后的历史事实清单（P0 阶段为空串，P1 接小模型摘要）。 */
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

    /** 追加一轮并维持容量上限。assistantDigest 截断防膨胀。 */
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
        history.addLast(new TurnSnapshot(preview(userText), digest(assistantText), turnSeq,
                injectedMessages));
        while (history.size() > MAX_HISTORY) {
            history.removeFirst();
        }
    }

    /**
     * 丢弃最后一轮问答（重新生成场景）：LLM 上下文不再包含该轮的问题与回答。
     * 历史为空返回 false。
     */
    public boolean dropLastTurn() {
        return history.pollLast() != null;
    }

    private static String preview(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    private static String digest(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 500 ? s : s.substring(0, 500) + "…[截断]";
    }
}
