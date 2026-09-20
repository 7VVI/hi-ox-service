package com.hiox.agent.context.archive;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** 测试/单进程用，原文永不淘汰；checkpoint 仅保留三份。 */
public final class InMemoryContextArchive implements ContextArchive {
    private final Map<String, Session> sessions = new HashMap<>();

    private static final class Session {
        final NavigableMap<Long, Turn> turns = new TreeMap<>();
        final Set<Long> inactive = new HashSet<>();
        final NavigableMap<Long, Checkpoint> checkpoints = new TreeMap<>();
    }

    @Override
    public synchronized void append(String sessionId, Turn turn) {
        ArchiveSupport.session(sessionId);
        Objects.requireNonNull(turn, "turn");
        Session session = sessions.computeIfAbsent(sessionId, ignored -> new Session());
        Turn previous = session.turns.putIfAbsent(turn.turnSeq(), turn);
        if (previous != null && !previous.equals(turn)) throw new IllegalStateException("Immutable turn conflict");
    }

    @Override
    public synchronized List<Turn> read(String sessionId, long afterTurnSeq, int limit) {
        ArchiveSupport.session(sessionId);
        ArchiveSupport.limit(limit);
        Session session = sessions.get(sessionId);
        return session == null ? List.of() : session.turns.tailMap(afterTurnSeq, false).values().stream()
                .filter(turn -> !session.inactive.contains(turn.turnSeq())).limit(limit).toList();
    }

    @Override
    public synchronized Optional<Checkpoint> latest(String sessionId) {
        Session session = sessions.get(ArchiveSupport.session(sessionId));
        return session == null ? Optional.empty() : session.checkpoints.descendingMap().entrySet().stream()
                .limit(3).filter(entry -> entry.getKey() == entry.getValue().version() && entry.getValue().valid())
                .map(Map.Entry::getValue).findFirst();
    }

    @Override
    public synchronized boolean commit(String sessionId, long expectedVersion, Checkpoint next) {
        ArchiveSupport.session(sessionId);
        Session session = sessions.get(sessionId);
        Checkpoint previous = session == null || session.checkpoints.isEmpty()
                ? null : session.checkpoints.lastEntry().getValue();
        if (previous != null && session.checkpoints.lastKey() != previous.version()) {
            throw new IllegalStateException("Corrupt archive head; repair required");
        }
        if (!ArchiveSupport.advances(expectedVersion, previous, next) || session == null
                || !session.turns.containsKey(next.coveredThroughTurnSeq())
                || session.inactive.contains(next.coveredThroughTurnSeq())) return false;
        session.checkpoints.put(next.version(), next);
        while (session.checkpoints.size() > 3) session.checkpoints.pollFirstEntry();
        return true;
    }

    @Override
    public synchronized void supersede(String sessionId, long turnSeq) {
        Session session = sessions.get(ArchiveSupport.session(sessionId));
        if (session != null && session.turns.containsKey(turnSeq)) session.inactive.add(turnSeq);
    }
}
