package com.hiox.storage.mysql;

import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.SequencedEvent;
import com.hiox.agent.rollout.RolloutStore;
import com.hiox.common.Json;
import com.hiox.storage.mysql.entity.RolloutEventEntity;
import com.hiox.storage.mysql.mapper.RolloutEventMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 事件流水（Rollout）MySQL 版：JSON 列整行存储（MyBatis-Plus Mapper）。
 * 相比文件版：天然支持多副本并发追加与断线重放；对象存储归档钩子见 TODO(P2)。
 */
public final class MySqlRolloutStore implements RolloutStore {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(MySqlRolloutStore.class);

    private final RolloutEventMapper rollout;

    public MySqlRolloutStore(RolloutEventMapper rollout) {
        this.rollout = rollout;
    }

    @Override
    public void append(String sessionId, SequencedEvent event) {
        var row = new RolloutEventEntity();
        row.setConversationId(sessionId);
        row.setSeq(event.seq());
        row.setTs(Instant.now());
        row.setEventType(eventTypeOf(event.payload()));
        row.setPayload(Json.toJson(event.payload()));
        int n = rollout.append(row);
        if (n == 0) {
            // 主键 (conversation_id, seq) 冲突：seq 分配与持久化不一致（如重启后未播种序号），
            // 事件被 IGNORE 丢弃——降级为可见告警，便于定位回放缺失类问题
            log.warn("[rollout] 会话 {} seq={} 主键冲突未落库（检查事件序号播种）: {}",
                    sessionId, event.seq(), row.getEventType());
        }
    }

    @Override
    public List<SequencedEvent> replayAfter(String sessionId, long afterSeq) {
        var out = new ArrayList<SequencedEvent>();
        for (RolloutEventEntity row : rollout.selectAfter(sessionId, afterSeq)) {
            try {
                AgentEvent payload = Json.MAPPER.readValue(row.getPayload(), AgentEvent.class);
                out.add(new SequencedEvent(row.getSeq(),
                        row.getTs() == null ? Instant.now() : row.getTs(), payload));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("rollout 重放失败: " + e.getMessage(), e);
            }
        }
        return out;
    }

    @Override
    public long tailSeq(String sessionId) {
        return rollout.tailSeq(sessionId);
    }

    /** data 帧里的 type 字段即协议事件名（turn.started 等），与 §14.2 对齐。 */
    static String eventTypeOf(AgentEvent payload) {
        try {
            var tree = Json.MAPPER.valueToTree(payload);
            return Optional.ofNullable(tree.path("type").textValue())
                    .orElse(payload.getClass().getSimpleName());
        } catch (IllegalArgumentException e) {
            return payload.getClass().getSimpleName();
        }
    }
}
