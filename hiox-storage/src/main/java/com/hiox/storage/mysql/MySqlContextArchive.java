package com.hiox.storage.mysql;

import com.hiox.agent.context.archive.ContextArchive;
import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import com.hiox.storage.mysql.mapper.ContextArchiveMapper;
import com.hiox.storage.mysql.mapper.ContextArchiveMapper.TurnRow;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 原文与 checkpoint 独立存储；专用 head 行锁串行化同会话所有写操作，跨实例同样有效。
 * 构造器通过 mapper 幂等建表，失败直接抛出，不把未落盘误报为成功。
 * 损坏最高版本时 latest 可回退，但 commit 明确抛错要求修复，绝不覆盖或跳过该版本。
 */
public final class MySqlContextArchive implements ContextArchive {
    private final ContextArchiveMapper mapper;
    private final TransactionTemplate tx;

    public MySqlContextArchive(ContextArchiveMapper mapper, TransactionTemplate tx) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.tx = Objects.requireNonNull(tx, "tx");
        mapper.createHeadTable();
        mapper.createTurnTable();
        mapper.createCheckpointTable();
    }

    @Override
    public void append(String sessionId, Turn turn) {
        session(sessionId);
        Objects.requireNonNull(turn, "turn");
        tx.executeWithoutResult(status -> {
            lock(sessionId);
            TurnRow previous = mapper.selectTurn(sessionId, turn.turnSeq());
            if (previous != null) {
                if (!decode(previous).equals(turn)) throw new IllegalStateException("Immutable turn conflict");
                return;
            }
            if (mapper.insertTurn(sessionId, new TurnRow(turn.turnSeq(), turn.user(), turn.assistant(),
                    Json.toJson(turn.messages()), true)) != 1) {
                throw new IllegalStateException("Archived turn was not inserted");
            }
        });
    }

    @Override
    public List<Turn> read(String sessionId, long afterTurnSeq, int limit) {
        session(sessionId);
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("limit must be 1..50");
        return mapper.readTurns(sessionId, afterTurnSeq, limit).stream().map(MySqlContextArchive::decode).toList();
    }

    @Override
    public Optional<Checkpoint> latest(String sessionId) {
        session(sessionId);
        return mapper.recentCheckpoints(sessionId).stream().limit(3)
                .filter(Objects::nonNull).filter(Checkpoint::valid).findFirst();
    }

    @Override
    public boolean commit(String sessionId, long expectedVersion, Checkpoint next) {
        session(sessionId);
        return Boolean.TRUE.equals(tx.execute(status -> {
            lock(sessionId);
            // FOR UPDATE 当前读：即便加入外层 REPEATABLE READ 事务，也不能使用旧快照验证 CAS。
            List<Checkpoint> checkpoints = mapper.lockCheckpoints(sessionId);
            Checkpoint previous = checkpoints.isEmpty() ? null : checkpoints.getFirst();
            if (!checkpoints.isEmpty() && (previous == null || !previous.valid())) {
                throw new IllegalStateException("Corrupt archive head; repair required");
            }
            if (expectedVersion < 0 || expectedVersion == Long.MAX_VALUE || next == null || !next.valid()
                    || expectedVersion != (previous == null ? 0 : previous.version())
                    || next.version() != expectedVersion + 1
                    || next.coveredThroughTurnSeq() <= (previous == null ? -1 : previous.coveredThroughTurnSeq())) {
                return false;
            }
            TurnRow boundary = mapper.selectTurn(sessionId, next.coveredThroughTurnSeq());
            if (boundary == null || !boundary.active()) return false;
            decode(boundary); // 损坏原文不能用来确认一个新的覆盖边界。
            if (mapper.insertCheckpoint(sessionId, next) != 1) {
                throw new IllegalStateException("Checkpoint was not inserted");
            }
            mapper.pruneCheckpoints(sessionId, Math.max(1, next.version() - 2));
            return true;
        }));
    }

    @Override
    public void supersede(String sessionId, long turnSeq) {
        session(sessionId);
        tx.executeWithoutResult(status -> {
            lock(sessionId);
            TurnRow turn = mapper.selectTurn(sessionId, turnSeq);
            if (turn != null && turn.active() && mapper.supersedeTurn(sessionId, turnSeq) != 1) {
                throw new IllegalStateException("Archived turn was not superseded");
            }
        });
    }

    private void lock(String sessionId) {
        mapper.ensureHead(sessionId);
        if (!sessionId.equals(mapper.lockHead(sessionId))) throw new IllegalStateException("Archive session lock missing");
    }

    private static void session(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || sessionId.codePointCount(0, sessionId.length()) > 255
                || !StandardCharsets.UTF_8.newEncoder().canEncode(sessionId)) {
            throw new IllegalArgumentException("Invalid session id");
        }
    }

    private static Turn decode(TurnRow row) {
        try {
            List<AgentMessage> messages = Json.MAPPER.readerFor(Json.MAPPER.getTypeFactory()
                            .constructCollectionType(List.class, AgentMessage.class))
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(row.messagesJson());
            return new Turn(row.turnSeq(), row.user(), row.assistant(), messages);
        } catch (IOException | IllegalArgumentException | NullPointerException failure) {
            throw new IllegalStateException("Corrupt archived messages", failure);
        }
    }
}
