package com.hiox.storage.pg;

import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.SequencedEvent;
import com.hiox.agent.rollout.RolloutStore;
import com.hiox.common.Json;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 事件流水（Rollout）PostgreSQL 版：jsonb 整行存储。
 * 相比文件版：天然支持多副本并发追加与断线重放；对象存储归档钩子见 TODO(P2)。
 */
public final class PgRolloutStore implements RolloutStore {

    private final PgDatabase db;

    public PgRolloutStore(PgDatabase db) {
        this.db = db;
    }

    @Override
    public void append(String sessionId, SequencedEvent event) {
        try (var c = db.conn();
             var ps = c.prepareStatement("""
                 INSERT INTO rollout_event(conversation_id, seq, ts, event_type, payload)
                 VALUES (?,?,?,?,?::jsonb)
                 ON CONFLICT (conversation_id, seq) DO NOTHING""")) {
            ps.setString(1, sessionId);
            ps.setLong(2, event.seq());
            ps.setTimestamp(3, Timestamp.from(event.ts()));
            ps.setString(4, eventTypeOf(event.payload()));
            ps.setString(5, Json.toJson(event.payload()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("rollout 写库失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<SequencedEvent> replayAfter(String sessionId, long afterSeq) {
        var out = new ArrayList<SequencedEvent>();
        try (var c = db.conn();
             var ps = c.prepareStatement("""
                 SELECT seq, ts, payload FROM rollout_event
                 WHERE conversation_id=? AND seq>? ORDER BY seq ASC""")) {
            ps.setString(1, sessionId);
            ps.setLong(2, afterSeq);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    AgentEvent payload = Json.MAPPER.readValue(rs.getString("payload"), AgentEvent.class);
                    Timestamp ts = rs.getTimestamp("ts");
                    out.add(new SequencedEvent(rs.getLong("seq"),
                            ts == null ? Instant.now() : ts.toInstant(), payload));
                }
            }
            return out;
        } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("rollout 重放失败: " + e.getMessage(), e);
        }
    }

    @Override
    public long tailSeq(String sessionId) {
        try (var c = db.conn();
             var ps = c.prepareStatement(
                     "SELECT COALESCE(MAX(seq),0) FROM rollout_event WHERE conversation_id=?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            return 0L;
        }
    }

    /** data 帧里的 type 字段即协议事件名（turn.started 等），与 §14.2 对齐。 */
    static String eventTypeOf(AgentEvent payload) {
        try {
            var tree = Json.MAPPER.valueToTree(payload);
            return Optional.ofNullable(tree.path("type").textValue()).orElse(payload.getClass().getSimpleName());
        } catch (IllegalArgumentException e) {
            return payload.getClass().getSimpleName();
        }
    }
}
