package com.hiox.storage.mysql;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.agent.session.ClarifyPending;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.session.TurnSnapshot;
import com.hiox.common.Ids;
import com.hiox.common.Json;
import com.hiox.storage.mysql.entity.ConversationEntity;
import com.hiox.storage.mysql.entity.ConversationHistoryEntity;
import com.hiox.storage.mysql.mapper.ConversationHistoryMapper;
import com.hiox.storage.mysql.mapper.ConversationMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 会话持久化（MySQL / MyBatis-Plus）。多副本安全要点：
 * - TurnLock 用 busy 条件更新实现（跨实例互斥）；
 * - busy_since 超过 2×看门狗周期视为实例崩溃残留，允许抢占（自愈，不会永久锁死会话）；
 * - 槽位/摘要/挂起澄清以 JSON 列存储，历史快照独立表便于后续“优质会话回流知识库”；
 * - save 走事务模板：状态列更新与历史快照重建原子提交。
 */
public final class MySqlSessionRepository implements SessionRepository {

    private static final Logger log = LoggerFactory.getLogger(MySqlSessionRepository.class);
    private static final Duration LOCK_STEAL_AFTER = Duration.ofMinutes(6);

    private final ConversationMapper conversations;
    private final ConversationHistoryMapper history;
    private final TransactionTemplate tx;

    public MySqlSessionRepository(ConversationMapper conversations,
                               ConversationHistoryMapper history,
                               TransactionTemplate tx) {
        this.conversations = conversations;
        this.history = history;
        this.tx = tx;
        try {
            if (history.countShortTextColumns() > 0) {
                history.expandHistoryTextColumns();
                log.info("[context] 会话原文列已扩容为 LONGTEXT");
            }
        } catch (RuntimeException failure) {
            log.warn("[context] 会话原文列迁移失败，请检查数据库 DDL 权限: {}", failure.getClass().getSimpleName());
        }
    }

    @Override
    public SessionState create(String userId, String channel) {
        var s = new SessionState(Ids.id("conv"), userId, channel == null ? "web" : channel);
        var e = new ConversationEntity();
        e.setId(s.id());
        e.setUserId(userId);
        e.setChannel(s.channel());
        e.setSlotMemory("{}");
        conversations.insert(e);
        return s;
    }

    /**
     * 轻量标题更新：只写 title 单字段，不重写历史快照。
     * 标题线程与回合线程并发时不再产生 (conversation_id, turn_seq) 唯一键竞争。
     */
    @Override
    public void updateTitle(SessionState state) {
        conversations.updateTitle(state.id(), state.title());
    }

    @Override
    public Optional<SessionState> find(String sessionId) {
        ConversationEntity e = conversations.selectById(sessionId);
        if (e == null) {
            return Optional.empty();
        }
        SessionState state = new SessionState(e.getId(), e.getUserId(), e.getChannel());
        state.setTitle(e.getTitle());
        state.setSkillListing(e.getSkillListing());
        state.setRollingSummary(nz(e.getRollingSummary()));
        state.slots().loadFrom(parseSlots(e.getSlotMemory()));
        state.setPendingClarify(parsePending(e.getPendingClarify()));

        // 近期历史（最多回填 MAX_HISTORY 条，新→旧取回后反转）
        List<ConversationHistoryEntity> rows = history.selectHistoryDesc(sessionId,
                SessionState.MAX_HISTORY);
        var snapshots = new java.util.ArrayList<TurnSnapshot>(rows.size());
        for (ConversationHistoryEntity row : rows) {
            snapshots.add(new TurnSnapshot(row.getUserPreview(), row.getAssistantDigest(),
                    row.getTurnSeq(), readInjected(row.getInjectedMessagesJson())));
        }
        java.util.Collections.reverse(snapshots);
        snapshots.forEach(t -> state.history().addLast(t));
        return Optional.of(state);
    }

    /** 保存：状态列覆盖 + 历史快照重建，事务内原子提交。 */
    @Override
    public void save(SessionState state) {
        var slots = Json.MAPPER.createObjectNode();
        state.slots().snapshot().forEach(slots::put);

        String pending = null;
        ClarifyPending pc = state.pendingClarify();
        if (pc != null) {
            var node = Json.MAPPER.createObjectNode();
            node.put("question", pc.question()).put("allowFreeText", pc.allowFreeText());
            ArrayNode opts = node.putArray("options");
            for (var o : pc.options()) {
                var on = opts.addObject();
                on.put("id", o.id()).put("label", o.label());
                if (o.hint() != null) on.put("hint", o.hint());
            }
            pending = Json.toJson(node);
        }

        ConversationEntity e = conversations.selectById(state.id());
        if (e == null) {
            log.error("[mysql] save session {} failed: 会话不存在", state.id());
            return;
        }
        e.setTitle(state.title());
        e.setSkillListing(state.skillListing());
        e.setRollingSummary(nz(state.rollingSummary()));
        e.setSlotMemory(Json.toJson(slots));
        e.setPendingClarify(pending);

        tx.executeWithoutResult(status -> {
            conversations.updateById(e);
            history.deleteHistory(state.id());
            for (TurnSnapshot t : state.history()) {
                var row = new ConversationHistoryEntity();
                row.setConversationId(state.id());
                row.setTurnSeq(t.turnSeq());
                row.setUserPreview(nz(t.userPreview()));
                row.setAssistantDigest(nz(t.assistantDigest()));
                row.setInjectedMessagesJson(t.injectedMessages().isEmpty()
                        ? null : Json.toJson(t.injectedMessages()));
                history.insertHistory(row);
            }
        });
    }

    @Override
    public boolean tryLockTurn(String sessionId) {
        // busy=false 或 busy 超时（崩溃残留）时可抢占
        return conversations.markBusy(sessionId, LOCK_STEAL_AFTER.toSeconds()) == 1;
    }

    @Override
    public void unlockTurn(String sessionId) {
        conversations.releaseBusy(sessionId);
    }

    // ------------------------------------------------------------- helpers

    private static java.util.Map<String, String> parseSlots(String json) {
        var map = new java.util.LinkedHashMap<String, String>();
        try {
            JsonNode slots = Json.readTree(json == null ? "{}" : json);
            slots.properties().forEach(p -> map.put(p.getKey(), p.getValue().asText()));
        } catch (Exception ignoreJsonBroken) {
            // 规格列损坏视为空，主字段仍可返回
        }
        return map;
    }

    private static ClarifyPending parsePending(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode p = Json.readTree(json);
            var options = new java.util.ArrayList<com.hiox.agent.dto.ClarifyOption>();
            for (JsonNode o : p.path("options")) {
                options.add(new com.hiox.agent.dto.ClarifyOption(
                        o.path("id").asText(), o.path("label").asText(),
                        o.hasNonNull("hint") ? o.get("hint").asText() : null));
            }
            return new ClarifyPending(p.path("question").asText(""), List.copyOf(options),
                    p.path("allowFreeText").asBoolean(true));
        } catch (Exception ignoreJsonBroken) {
            return null;
        }
    }

    /** injected_messages JSON 文本 → List&lt;AgentMessage&gt;；空/损坏返回空列表。 */
    private static List<com.hiox.model.chat.AgentMessage> readInjected(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            var type = Json.MAPPER.getTypeFactory()
                    .constructCollectionType(List.class, com.hiox.model.chat.AgentMessage.class);
            return Json.MAPPER.readValue(raw, type);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
