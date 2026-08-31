package com.hiox.agent.event;

import java.time.Instant;

/** 带全局递增序号的事件信封：SSE 的 id / rollout 行的 seq 都来自它。 */
public record SequencedEvent(long seq, Instant ts, AgentEvent payload) {
}
