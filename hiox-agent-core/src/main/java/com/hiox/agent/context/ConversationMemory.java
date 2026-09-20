package com.hiox.agent.context;

import com.hiox.agent.context.archive.ContextArchive;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.session.TurnSnapshot;
import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 会话长期记忆：原文归档是唯一真实源，检查点与工作窗口都是可重建的派生视图。
 *
 * <p>压缩按批次而非每轮触发；检查点提交失败时绝不发布新摘要（宁可欠压），
 * 但工作窗口仍会收敛，被移出窗口的原文可经 recall_raw 回取。</p>
 */
public final class ConversationMemory {

    private static final Logger log = LoggerFactory.getLogger(ConversationMemory.class);
    private static final int PAGE = 50;
    /** 恢复期最多装载的原文轮数：超出部分只留在归档里，靠 recall_raw 取回。 */
    private static final int RESTORE_CAP = 200;

    private final ContextPolicy policy;
    private final ContextArchive archive;
    private final Summary summary;
    private final ContextTokenCounter counter;

    ConversationMemory(ContextPolicy policy, ContextArchive archive, Summary summary, ContextTokenCounter counter) {
        this.policy = policy;
        this.archive = archive;
        this.summary = summary;
        this.counter = counter;
    }

    @FunctionalInterface
    interface Summary {
        String summarize(String previous, List<AgentMessage> messages, long deadline);
    }

    public ContextArchive archive() {
        return archive;
    }

    /** 从检查点 + 原文重建工作窗口；已是最新状态时不会再次摘要（幂等，可每回合调用）。 */
    public void restore(SessionState state, long remainingMs) {
        long deadline = deadline(remainingMs);
        var checkpoint = archive.latest(state.id());
        if (checkpoint.isEmpty() && archive.read(state.id(), -1, 1).isEmpty() && !state.history().isEmpty()) {
            for (var turn : state.history()) archive.append(state.id(), archived(turn));
        }
        long covered = checkpoint.map(ContextArchive.Checkpoint::coveredThroughTurnSeq).orElse(-1L);
        var loaded = new ArrayList<TurnSnapshot>();
        for (long cursor = covered; ; ) {
            var page = archive.read(state.id(), cursor, PAGE);
            if (page.isEmpty()) break;
            for (var turn : page) loaded.add(snapshot(turn));
            cursor = page.getLast().turnSeq();
            if (loaded.size() > RESTORE_CAP) {
                log.warn("[context] session={} 活跃原文超过 {} 轮，仅保留最近部分，更早原文靠 recall_raw 回取",
                        state.id(), RESTORE_CAP);
                loaded = new ArrayList<>(loaded.subList(loaded.size() - RESTORE_CAP, loaded.size()));
            }
        }
        state.history().clear();
        loaded.forEach(state.history()::addLast);
        state.setRollingSummary(typed(checkpoint.map(ContextArchive.Checkpoint::summary)
                .orElse(state.rollingSummary())));
        if (state.history().size() >= policy.maintenanceTurns()) compact(state, deadline, true);
    }

    /** 原文先落归档，再进工作窗口；派生压缩失败不能影响本轮已被持久化的事实。 */
    public void record(SessionState state, ContextArchive.Turn turn, long remainingMs) {
        archive.append(state.id(), turn);
        state.history().addLast(snapshot(turn));
        try {
            maintain(state, remainingMs);
        } catch (RuntimeException failure) {
            log.warn("[context] session={} 压缩失败，保留原文与工作窗口: {}", state.id(), failure.getClass().getSimpleName());
            capWindow(state);
        }
    }

    public void maintain(SessionState state, long remainingMs) {
        var messages = new ArrayList<AgentMessage>();
        state.history().forEach(turn -> messages.addAll(turn.replay()));
        int tokens = counter.count(List.copyOf(messages), List.of(), policy.imageTokens());
        boolean overCount = state.history().size() >= policy.maintenanceTurns();
        boolean overTokens = tokens > policy.inputTokenBudget() * 0.8
                && state.history().size() > policy.retainedTurns();
        if (overCount || overTokens) compact(state, deadline(remainingMs), false);
    }

    /** 重新生成只让最后一轮退出活跃分支，原文永不删除；已归档轮次不允许改写。 */
    public void supersedeLast(SessionState state) {
        if (state.history().isEmpty()) return;
        long lastSeq = state.history().getLast().turnSeq();
        var covered = archive.latest(state.id())
                .map(ContextArchive.Checkpoint::coveredThroughTurnSeq).orElse(-1L);
        if (covered >= lastSeq) throw new ContextLimitException("该轮已归档为长期记忆，不能重新生成");
        archive.supersede(state.id(), lastSeq);
        state.history().removeLast();
    }

    /**
     * @param publishInMemoryOnFailure 恢复期允许把新摘要只用于本进程内存（不落检查点），
     *                                 以保证窗口收敛；正常回合则宁可不压也不发布未持久化的摘要。
     */
    private void compact(SessionState state, long deadline, boolean publishInMemoryOnFailure) {
        int remove = state.history().size() - policy.retainedTurns();
        if (remove <= 0) return;
        var trimmed = List.copyOf(new ArrayList<>(state.history()).subList(0, remove));
        var previous = archive.latest(state.id()).map(ContextArchive.Checkpoint::summary).orElse(state.rollingSummary());
        long version = archive.latest(state.id()).map(ContextArchive.Checkpoint::version).orElse(0L);
        var messages = new ArrayList<AgentMessage>();
        for (var turn : trimmed) {
            archive.append(state.id(), archived(turn));
            messages.add(AgentMessage.user("[历史原文 turn_seq=" + turn.turnSeq() + "]"));
            messages.addAll(turn.replay());
        }
        String digest = digest(state.id(), version, trimmed);
        String compacted = typed(summary.summarize(typed(previous), List.copyOf(messages), deadline));
        if (compacted.length() > policy.summaryChars()) {
            throw new ContextLimitException("结构化记忆超出预算，放弃本次压缩");
        }
        var next = ContextArchive.Checkpoint.create(version + 1, trimmed.getLast().turnSeq(), compacted, digest);
        boolean persisted;
        try {
            persisted = archive.commit(state.id(), version, next);
        } catch (RuntimeException refused) {
            log.warn("[context] session={} 检查点提交被拒绝（版本 {}），改用内存工作记忆: {}",
                    state.id(), next.version(), refused.getClass().getSimpleName());
            persisted = false;
        }
        if (!persisted) {
            if (publishInMemoryOnFailure) {
                for (int i = 0; i < remove && !state.history().isEmpty(); i++) state.history().removeFirst();
                state.setRollingSummary(compacted);
            } else {
                capWindow(state);
            }
            return;
        }
        for (int i = 0; i < remove; i++) state.history().removeFirst();
        state.setRollingSummary(compacted);
        log.info("[context] session={} checkpoint={} 覆盖至轮 {}，压缩 {} 轮，工作窗口 {} 轮",
                state.id(), next.version(), next.coveredThroughTurnSeq(), remove, state.history().size());
    }

    /** 压缩不可用时也要保证内存窗口有界；被移出的原文仍可从归档回取。 */
    private void capWindow(SessionState state) {
        while (state.history().size() > policy.maintenanceTurns()) state.history().removeFirst();
    }

    private String typed(String summary) {
        if (summary == null || summary.isBlank()) return "";
        try {
            return CompactedContext.parse(summary).toXml();
        } catch (IllegalArgumentException legacyNotTyped) {
            return CompactedContext.extractive(summary, List.of(), policy.summaryChars()).toXml();
        }
    }

    private static ContextArchive.Turn archived(TurnSnapshot turn) {
        return new ContextArchive.Turn(turn.turnSeq(), turn.userPreview(), turn.assistantDigest(), turn.replay());
    }

    private static TurnSnapshot snapshot(ContextArchive.Turn turn) {
        int userIndex = turn.messages().size();
        for (int i = 0; i < turn.messages().size(); i++) {
            var message = turn.messages().get(i);
            if (message.role() == AgentMessage.Role.USER && message.safeText().equals(turn.user())) {
                userIndex = i;
                break;
            }
        }
        var injected = userIndex < turn.messages().size() ? turn.messages().subList(0, userIndex) : List.<AgentMessage>of();
        return new TurnSnapshot(turn.user(), turn.assistant(), turn.turnSeq(), injected, turn.messages());
    }

    /** 压缩源指纹：绑定会话、前序检查点与被压缩轮次原文，供审计“这条摘要由哪些原文生成”。 */
    private static String digest(String sessionId, long previousVersion, List<TurnSnapshot> source) {
        String raw = sessionId + "\n" + previousVersion + "\n" + Json.toJson(source.stream().map(ConversationMemory::archived).toList());
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static long deadline(long remainingMs) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, remainingMs));
    }
}
