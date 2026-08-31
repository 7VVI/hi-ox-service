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

    /** 追加一轮并维持容量上限。assistantDigest 截断防膨胀。 */
    public void addTurn(String userText, String assistantText, long turnSeq) {
        history.addLast(new TurnSnapshot(preview(userText), digest(assistantText), turnSeq));
        while (history.size() > MAX_HISTORY) {
            history.removeFirst();
        }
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
