package com.hiox.storage.mysql;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hiox.agent.session.ClarifyPending;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.session.SessionState;
import com.hiox.common.Ids;
import com.hiox.common.Json;
import com.hiox.storage.mysql.entity.ConversationEntity;
import com.hiox.storage.mysql.mapper.ConversationMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 会话持久化（MySQL / MyBatis-Plus）——<b>只存会话元数据</b>。
 * 原始对话与摘要的唯一事实源是 append-only 的 chat_context_turn / chat_context_checkpoint，
 * 本仓储既不读写原文，也绝不删除或重建它。多副本安全要点：
 * - TurnLock 用 busy 条件更新实现（跨实例互斥）；
 * - busy_since 超过 2×看门狗周期视为实例崩溃残留，允许抢占（自愈，不会永久锁死会话）。
 */
public final class MySqlSessionRepository implements SessionRepository {

    private static final Logger log = LoggerFactory.getLogger(MySqlSessionRepository.class);
    private static final Duration LOCK_STEAL_AFTER = Duration.ofMinutes(6);

    private final ConversationMapper conversations;
    private final TransactionTemplate tx;

    public MySqlSessionRepository(ConversationMapper conversations, TransactionTemplate tx) {
        this.conversations = conversations;
        this.tx = tx;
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
        // 旧列仅作 legacy 迁移源（首次恢复时被吸收进归档检查点），不再回填热区投影。
        state.setRollingSummary(nz(e.getRollingSummary()));
        state.slots().loadFrom(parseSlots(e.getSlotMemory()));
        state.setPendingClarify(parsePending(e.getPendingClarify()));
        return Optional.of(state);
    }

    /**
     * 保存<b>会话元数据</b>（标题/技能目录/槽位/挂起澄清）。
     * 原始对话与摘要是 append-only 的归档事实源，不在此写入，也绝不删除重建。
     */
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
        e.setSlotMemory(Json.toJson(slots));
        e.setPendingClarify(pending);

        tx.executeWithoutResult(status -> conversations.updateById(e));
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

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
