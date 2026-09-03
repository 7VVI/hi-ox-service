package com.hiox.storage.pg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.agent.session.ClarifyPending;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.session.SlotMemory;
import com.hiox.agent.session.TurnSnapshot;
import com.hiox.common.Ids;
import com.hiox.common.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 会话持久化（PostgreSQL）。多副本安全要点：
 * - TurnLock 用 busy 条件更新实现（跨实例互斥）；
 * - busy_since 超过 2×看门狗周期视为实例崩溃残留，允许抢占（自愈，不会永久锁死会话）；
 * - 槽位/摘要/挂起澄清以 JSONB 存储，历史快照独立表便于后续“优质会话回流知识库”。
 */
public final class PgSessionRepository implements SessionRepository {

    private static final Logger log = LoggerFactory.getLogger(PgSessionRepository.class);
    private static final Duration LOCK_STEAL_AFTER = Duration.ofMinutes(6);

    private final PgDatabase db;

    public PgSessionRepository(PgDatabase db) {
        this.db = db;
    }

    @Override
    public SessionState create(String userId, String channel) {
        var s = new SessionState(Ids.id("conv"), userId, channel == null ? "web" : channel);
        try (var c = db.conn();
             var ps = c.prepareStatement("""
                 INSERT INTO conversation(id, user_id, channel, slot_memory)
                 VALUES (?,?,?, '{}'::jsonb)""")) {
            ps.setString(1, s.id());
            ps.setString(2, userId);
            ps.setString(3, s.channel());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("创建会话失败: " + e.getMessage(), e);
        }
        return s;
    }

    @Override
    public Optional<SessionState> find(String sessionId) {
        try (var c = db.conn();
             var ps = c.prepareStatement("""
                 SELECT id,user_id,channel,title,skill_listing,rolling_summary,slot_memory,pending_clarify
                 FROM conversation WHERE id=?""")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(hydrate(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("加载会话失败: " + e.getMessage(), e);
        }
    }

    private SessionState hydrate(ResultSet rs) throws SQLException {
        var state = new SessionState(rs.getString("id"), rs.getString("user_id"), rs.getString("channel"));
        state.setTitle(rs.getString("title"));
        state.setSkillListing(rs.getString("skill_listing"));
        state.setRollingSummary(rs.getString("rolling_summary"));

        JsonNode slots = Json.readTree(rs.getString("slot_memory"));
        var map = new java.util.LinkedHashMap<String, String>();
        slots.properties().forEach(p -> map.put(p.getKey(), p.getValue().asText()));
        state.slots().loadFrom(map);

        String pendingRaw = rs.getString("pending_clarify");
        if (pendingRaw != null && !pendingRaw.isBlank()) {
            JsonNode p = Json.readTree(pendingRaw);
            var options = new java.util.ArrayList<com.hiox.agent.dto.ClarifyOption>();
            for (JsonNode o : p.path("options")) {
                options.add(new com.hiox.agent.dto.ClarifyOption(
                        o.path("id").asText(), o.path("label").asText(),
                        o.hasNonNull("hint") ? o.get("hint").asText() : null));
            }
            state.setPendingClarify(new ClarifyPending(
                    p.path("question").asText(""), List.copyOf(options),
                    p.path("allowFreeText").asBoolean(true)));
        }

        // 近期历史（最多回填 MAX_HISTORY 条），含本轮注入消息（user/assistant 存根/tool）
        try (var ph = db.conn().prepareStatement("""
                SELECT user_preview, assistant_digest, turn_seq, injected_messages
                FROM conversation_history WHERE conversation_id=? ORDER BY turn_seq DESC LIMIT ?
                """)) {
            ph.setString(1, state.id());
            ph.setInt(2, SessionState.MAX_HISTORY);
            try (ResultSet hrs = ph.executeQuery()) {
                var list = new java.util.ArrayList<TurnSnapshot>();
                while (hrs.next()) {
                    list.add(new TurnSnapshot(hrs.getString(1), hrs.getString(2), hrs.getLong(3),
                            readInjected(hrs.getString(4))));
                }
                java.util.Collections.reverse(list);
                list.forEach(t -> state.history().addLast(t));
            }
        }
        return state;
    }

    /** injected_messages JSONB 数组 → List&lt;ChatMessage&gt;；空/损坏返回空列表。 */
    private static List<com.hiox.model.chat.ChatMessage> readInjected(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            var type = Json.MAPPER.getTypeFactory()
                    .constructCollectionType(List.class, com.hiox.model.chat.ChatMessage.class);
            return Json.MAPPER.readValue(raw, type);
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 保存：覆盖状态列 + 重建本会话历史快照（简单可靠；量级上来再换增量写）。 */
    @Override
    public void save(SessionState state) {
        try (var c = db.conn()) {
            c.setAutoCommit(false);
            try {
                ObjectNode slots = Json.MAPPER.createObjectNode();
                state.slots().snapshot().forEach(slots::put);

                ObjectNode pending = null;
                ClarifyPending pc = state.pendingClarify();
                if (pc != null) {
                    pending = Json.MAPPER.createObjectNode();
                    pending.put("question", pc.question()).put("allowFreeText", pc.allowFreeText());
                    ArrayNode opts = pending.putArray("options");
                    for (var o : pc.options()) {
                        var on = opts.addObject();
                        on.put("id", o.id()).put("label", o.label());
                        if (o.hint() != null) on.put("hint", o.hint());
                    }
                }

                try (var ps = c.prepareStatement("""
                        UPDATE conversation SET title=?, skill_listing=?, rolling_summary=?,
                               slot_memory=?::jsonb, pending_clarify=?::jsonb, last_active_at=now()
                        WHERE id=?""")) {
                    ps.setString(1, state.title());
                    ps.setString(2, state.skillListing());
                    ps.setString(3, nz(state.rollingSummary()));
                    ps.setString(4, Json.toJson(slots));
                    ps.setString(5, pending == null ? null : Json.toJson(pending));
                    ps.setString(6, state.id());
                    ps.executeUpdate();
                }

                try (var del = c.prepareStatement("DELETE FROM conversation_history WHERE conversation_id=?")) {
                    del.setString(1, state.id());
                    del.executeUpdate();
                }
                try (var ins = c.prepareStatement("""
                        INSERT INTO conversation_history(conversation_id,turn_seq,user_preview,assistant_digest,injected_messages)
                        VALUES (?,?,?,?,?::jsonb)""")) {
                    for (TurnSnapshot t : state.history()) {
                        ins.setString(1, state.id());
                        ins.setLong(2, t.turnSeq());
                        ins.setString(3, nz(t.userPreview()));
                        ins.setString(4, nz(t.assistantDigest()));
                        ins.setString(5, t.injectedMessages().isEmpty()
                                ? null : Json.toJson(t.injectedMessages()));
                        ins.addBatch();
                    }
                    ins.executeBatch();
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            log.error("[pg] save session {} failed: {}", state.id(), e.getMessage());
        }
    }

    @Override
    public boolean tryLockTurn(String sessionId) {
        // busy=false 或 busy 超时（崩溃残留）时可抢占
        try (var c = db.conn();
             var ps = c.prepareStatement("""
                 UPDATE conversation SET busy=TRUE, busy_since=now()
                 WHERE id=? AND (busy=FALSE OR busy_since < now() - (? || ' seconds')::interval)""")) {
            ps.setString(1, sessionId);
            ps.setLong(2, LOCK_STEAL_AFTER.toSeconds());
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            log.error("[pg] lock session {} failed: {}", sessionId, e.getMessage());
            return false; // 数据库异常按"忙"处理——降级不崩溃
        }
    }

    @Override
    public void unlockTurn(String sessionId) {
        try (var c = db.conn();
             var ps = c.prepareStatement("UPDATE conversation SET busy=FALSE WHERE id=?")) {
            ps.setString(1, sessionId);
            ps.executeUpdate();
        } catch (SQLException e) {
            log.error("[pg] unlock session {} failed: {}", sessionId, e.getMessage());
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
