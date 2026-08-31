package com.hiox.agent.rollout;

import com.hiox.agent.event.SequencedEvent;

import java.util.List;

/**
 * 会话 rollout 存储（借鉴 codex 的 append-only jsonl 思路）。
 * 生产实现写本地盘+异步归档对象存储；测试用内存实现。
 */
public interface RolloutStore {

    void append(String sessionId, SequencedEvent event);

    /** 重放 seq 大于 afterSeq 的事件，按 seq 升序（断线续传 / 历史回放）。 */
    List<SequencedEvent> replayAfter(String sessionId, long afterSeq);

    /** 该会话当前最大 seq；无记录返回 0。 */
    long tailSeq(String sessionId);
}
