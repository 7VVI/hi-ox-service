package com.hiox.storage.mysql;

import com.hiox.agent.context.archive.ContextArchive.Checkpoint;
import com.hiox.agent.context.archive.ContextArchive.Turn;
import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import com.hiox.storage.mysql.mapper.ContextArchiveMapper;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

/** 纯内存 mapper/事务替身及 MyBatis XML 解析；不连接数据库、不添加 mock 依赖。 */
class MySqlContextArchiveTest {
    private static final String DIGEST = "12".repeat(32);

    private static Turn turn(long seq) {
        return new Turn(seq, "用户" + seq, "助手" + seq, List.of(AgentMessage.tool("call", "完整结果")));
    }

    private static Checkpoint cp(long version, long coverage) {
        return Checkpoint.create(version, coverage, "摘要" + coverage, DIGEST);
    }

    @Test
    void initializesOnlyDedicatedTablesAndPropagatesDdlFailure() {
        FakeMapper mapper = new FakeMapper();
        new MySqlContextArchive(mapper, transactions(mapper));
        assertEquals(List.of("head", "turn", "checkpoint"), mapper.ddl);
        mapper.failDdl = true;
        assertThrows(IllegalStateException.class, () -> new MySqlContextArchive(mapper, transactions(mapper)));
    }

    @Test
    void immutableAppendPaginationIsolationAndSupersede() {
        FakeMapper mapper = new FakeMapper();
        var archive = new MySqlContextArchive(mapper, transactions(mapper));
        for (int i = 60; i >= 1; i--) archive.append("s", turn(i));
        archive.append("s", turn(1));
        archive.append("S", new Turn(1, "other", null, List.of()));
        assertThrows(IllegalStateException.class, () -> archive.append("s", new Turn(1, "different", "", List.of())));
        archive.supersede("s", 2);
        archive.supersede("s", 2);
        archive.supersede("s", 100);
        archive.append("s", turn(2));
        assertEquals(List.of(turn(1), turn(3)), archive.read("s", 0, 2));
        assertEquals(50, archive.read("s", 0, 50).size());
        assertEquals(List.of(turn(60)), archive.read("s", 59, 50));
        assertEquals("other", archive.read("S", 0, 50).getFirst().user());
        assertTrue(archive.read("missing", 0, 50).isEmpty());
        assertEquals(60, mapper.turns.get("s").size());
        assertFalse(mapper.turns.get("s").get(2L).active());
        assertThrows(IllegalArgumentException.class, () -> archive.read("s", 0, 51));
        assertThrows(IllegalArgumentException.class, () -> archive.read("s", 0, 0));
        assertEquals(50, mapper.lastLimit);
        assertTrue(mapper.lockCount >= 60);
    }

    @Test
    void checkpointCasValidityBoundaryAndRetention() {
        FakeMapper mapper = new FakeMapper();
        var archive = new MySqlContextArchive(mapper, transactions(mapper));
        archive.append("other", turn(1));
        assertFalse(archive.commit("s", 0, cp(1, 1)));
        archive.append("s", turn(1));
        archive.append("s", turn(9));
        assertFalse(archive.commit("s", 0, cp(1, 5)));
        assertFalse(archive.commit("s", 0, cp(2, 1)));
        assertFalse(archive.commit("s", 0, new Checkpoint(1, 1, "bad", DIGEST, DIGEST)));
        assertFalse(archive.commit("s", -1, cp(1, 1)));
        assertTrue(archive.commit("s", 0, cp(1, 1)));
        assertFalse(archive.commit("s", 0, cp(1, 9)));
        assertFalse(archive.commit("s", 1, cp(2, 1)));
        archive.supersede("s", 9);
        assertFalse(archive.commit("s", 1, cp(2, 9)));
        for (int i = 2; i <= 5; i++) {
            archive.append("s", turn(i));
            assertTrue(archive.commit("s", i - 1, cp(i, i)));
        }
        assertEquals(List.of(3L, 4L, 5L), List.copyOf(mapper.checkpoints.get("s").keySet()));
        assertEquals(cp(5, 5), archive.latest("s").orElseThrow());
        assertTrue(archive.latest("other").isEmpty());
        assertEquals(5, archive.read("s", 0, 50).size());
        assertEquals(6, mapper.turns.get("s").size());
    }

    @Test
    void corruptHeadFallsBackWithinThreeButFailsWritesExplicitly() {
        FakeMapper mapper = new FakeMapper();
        var archive = new MySqlContextArchive(mapper, transactions(mapper));
        for (int i = 1; i <= 4; i++) {
            archive.append("s", turn(i));
            assertTrue(archive.commit("s", i - 1, cp(i, i)));
        }
        for (int i = 4; i >= 2; i--) {
            mapper.checkpoints.get("s").put((long) i, new Checkpoint(i, i, "tampered", DIGEST, cp(i, i).checksum()));
            if (i > 2) assertEquals(cp(i - 1, i - 1), archive.latest("s").orElseThrow());
        }
        assertTrue(archive.latest("s").isEmpty());
        archive.append("s", turn(5));
        assertThrows(IllegalStateException.class, () -> archive.commit("s", 0, cp(1, 5)));
        assertThrows(IllegalStateException.class, () -> archive.commit("s", 4, cp(5, 5)));
    }

    @Test
    void failuresRollbackAndNeverReportSuccessOrReturnEmptyRaw() {
        FakeMapper mapper = new FakeMapper();
        var archive = new MySqlContextArchive(mapper, transactions(mapper));
        mapper.rejectInsert = true;
        assertThrows(IllegalStateException.class, () -> archive.append("s", turn(1)));
        mapper.rejectInsert = false;
        archive.append("s", turn(1));
        mapper.rejectInsert = true;
        assertThrows(IllegalStateException.class, () -> archive.commit("s", 0, cp(1, 1)));
        assertTrue(archive.latest("s").isEmpty());
        mapper.rejectInsert = false;
        mapper.failPrune = true;
        assertThrows(IllegalStateException.class, () -> archive.commit("s", 0, cp(1, 1)));
        assertTrue(archive.latest("s").isEmpty()); // 已插入的 checkpoint 必须随清理失败回滚。
        mapper.failPrune = false;
        assertTrue(archive.commit("s", 0, cp(1, 1)));
        mapper.turns.get("s").put(2L, new ContextArchiveMapper.TurnRow(2, "u", "a", "broken json", true));
        assertThrows(IllegalStateException.class, () -> archive.read("s", 1, 1));
        assertThrows(IllegalStateException.class, () -> archive.commit("s", 1, cp(2, 2)));
        mapper.failRead = true;
        assertThrows(IllegalStateException.class, () -> archive.latest("s"));
        mapper.failRead = false;
        mapper.missingLock = true;
        assertThrows(IllegalStateException.class, () -> archive.append("s", turn(3)));
        assertEquals(5, mapper.rollbacks);
    }

    @Test
    void twoInstancesSerializeCasThroughTransactionAndSessionHead() throws Exception {
        FakeMapper mapper = new FakeMapper();
        TransactionTemplate tx = transactions(mapper);
        var first = new MySqlContextArchive(mapper, tx);
        var second = new MySqlContextArchive(mapper, tx);
        first.append("s", turn(1));
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> { start.await(); return first.commit("s", 0, cp(1, 1)); });
            var b = pool.submit(() -> { start.await(); return second.commit("s", 0, cp(1, 1)); });
            start.countDown();
            assertNotEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, mapper.checkpoints.get("s").size());
        assertEquals(3, mapper.lockCount);
    }

    @Test
    void xmlParsesMapsAllRecordFieldsAndConstrainsEveryOperationToSession() throws Exception {
        Configuration configuration = new Configuration();
        configuration.setArgNameBasedConstructorAutoMapping(true);
        String resource = "mapper/ContextArchiveMapper.xml";
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(input);
            new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
        }
        String namespace = ContextArchiveMapper.class.getName() + ".";
        Map<String, Object> parameters = Map.of("sessionId", "s", "turnSeq", 1L, "afterTurnSeq", 0L,
                "limit", 50, "oldestVersion", 1L, "turn", new ContextArchiveMapper.TurnRow(1, "u", "a", "[]", true),
                "checkpoint", cp(1, 1));
        for (var method : ContextArchiveMapper.class.getDeclaredMethods()) {
            assertTrue(configuration.hasStatement(namespace + method.getName()), method.getName());
            var statement = configuration.getMappedStatement(namespace + method.getName());
            String sql = normalize(statement.getBoundSql(parameters).getSql());
            assertFalse(sql.contains("${"));
            if (!method.getName().startsWith("create")) {
                assertTrue(sql.contains("session_id"), method.getName());
                assertTrue(statement.getBoundSql(parameters).getParameterMappings().stream()
                        .anyMatch(mapping -> mapping.getProperty().equals("sessionId")));
            }
        }
        for (String lock : List.of("lockHead", "selectTurn", "lockCheckpoints")) {
            assertTrue(sql(configuration, namespace + lock, parameters).endsWith("FOR UPDATE"));
            assertFalse(configuration.getMappedStatement(namespace + lock).isUseCache());
            assertTrue(configuration.getMappedStatement(namespace + lock).isFlushCacheRequired());
        }
        assertTrue(sql(configuration, namespace + "readTurns", parameters)
                .contains("active = TRUE AND turn_seq > ? ORDER BY turn_seq ASC LIMIT ?"));
        assertTrue(sql(configuration, namespace + "recentCheckpoints", parameters).endsWith("ORDER BY version DESC LIMIT 3"));
        assertTrue(sql(configuration, namespace + "supersedeTurn", parameters).startsWith("UPDATE chat_context_turn SET active = FALSE"));
        assertEquals(5, configuration.getResultMap(namespace + "turnRow").getConstructorResultMappings().size());
        assertEquals(5, configuration.getResultMap(namespace + "checkpoint").getConstructorResultMappings().size());
        Set<String> mutable = Set.of("ensureHead", "insertTurn", "supersedeTurn", "insertCheckpoint", "pruneCheckpoints");
        for (String statement : mutable) assertFalse(sql(configuration, namespace + statement, parameters).contains("DELETE FROM chat_context_turn"));
        try (InputStream schema = getClass().getClassLoader().getResourceAsStream("db/schema.sql")) {
            assertNotNull(schema);
            String ddl = normalize(new String(schema.readAllBytes(), StandardCharsets.UTF_8));
            for (String create : List.of("createHeadTable", "createTurnTable", "createCheckpointTable")) {
                String createSql = sql(configuration, namespace + create, parameters);
                assertTrue(ddl.contains(createSql + ";"), create);
                assertTrue(createSql.contains("utf8mb4_0900_bin"));
                assertFalse(createSql.contains("CASCADE"));
            }
        }
    }

    private static String sql(Configuration configuration, String id, Object parameters) {
        return normalize(configuration.getMappedStatement(id).getBoundSql(parameters).getSql());
    }

    private static String normalize(String value) {
        return value.replaceAll("\\s+", " ").trim();
    }

    private static TransactionTemplate transactions(FakeMapper mapper) {
        return new TransactionTemplate(new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) {
                mapper.mutex.lock();
                mapper.inTransaction.set(true);
                mapper.backupTurns = copy(mapper.turns);
                mapper.backupCheckpoints = copy(mapper.checkpoints);
                return new SimpleTransactionStatus();
            }
            @Override public void commit(TransactionStatus status) { finish(); }
            @Override public void rollback(TransactionStatus status) {
                mapper.turns = mapper.backupTurns;
                mapper.checkpoints = mapper.backupCheckpoints;
                mapper.rollbacks++;
                finish();
            }
            private void finish() {
                mapper.headLocked.remove();
                mapper.inTransaction.remove();
                mapper.mutex.unlock();
            }
        });
    }

    private static <T> Map<String, NavigableMap<Long, T>> copy(Map<String, NavigableMap<Long, T>> source) {
        Map<String, NavigableMap<Long, T>> copy = new HashMap<>();
        source.forEach((sid, values) -> copy.put(sid, new TreeMap<>(values)));
        return copy;
    }

    private static final class FakeMapper implements ContextArchiveMapper {
        final List<String> ddl = new ArrayList<>();
        final ReentrantLock mutex = new ReentrantLock();
        final ThreadLocal<Boolean> inTransaction = ThreadLocal.withInitial(() -> false);
        final ThreadLocal<String> headLocked = new ThreadLocal<>();
        Map<String, NavigableMap<Long, TurnRow>> turns = new HashMap<>();
        Map<String, NavigableMap<Long, Checkpoint>> checkpoints = new HashMap<>();
        Map<String, NavigableMap<Long, TurnRow>> backupTurns;
        Map<String, NavigableMap<Long, Checkpoint>> backupCheckpoints;
        int lastLimit;
        int lockCount;
        int rollbacks;
        boolean failDdl;
        boolean rejectInsert;
        boolean failPrune;
        boolean failRead;
        boolean missingLock;

        @Override public void createHeadTable() {
            if (failDdl) throw new IllegalStateException("DDL denied");
            ddl.add("head");
        }
        @Override public void createTurnTable() { ddl.add("turn"); }
        @Override public void createCheckpointTable() { ddl.add("checkpoint"); }
        @Override public int ensureHead(String sid) { assertTrue(inTransaction.get()); return 1; }
        @Override public String lockHead(String sid) {
            assertTrue(inTransaction.get());
            if (missingLock) return null;
            headLocked.set(sid);
            lockCount++;
            return sid;
        }
        private void locked(String sid) {
            assertTrue(inTransaction.get());
            assertEquals(sid, headLocked.get(), "must lock this session before all archive writes/current reads");
        }
        @Override public TurnRow selectTurn(String sid, long seq) {
            locked(sid);
            return turns.getOrDefault(sid, new TreeMap<>()).get(seq);
        }
        @Override public List<TurnRow> readTurns(String sid, long after, int limit) {
            lastLimit = limit;
            return turns.getOrDefault(sid, new TreeMap<>()).tailMap(after, false).values().stream()
                    .filter(TurnRow::active).limit(limit).toList();
        }
        @Override public int insertTurn(String sid, TurnRow turn) {
            locked(sid);
            if (rejectInsert) return 0;
            if (turns.computeIfAbsent(sid, ignored -> new TreeMap<>()).putIfAbsent(turn.turnSeq(), turn) != null) {
                throw new IllegalStateException("duplicate turn");
            }
            return 1;
        }
        @Override public int supersedeTurn(String sid, long seq) {
            locked(sid);
            TurnRow row = selectTurn(sid, seq);
            if (row == null || !row.active()) return 0;
            turns.get(sid).put(seq, new TurnRow(seq, row.user(), row.assistant(), row.messagesJson(), false));
            return 1;
        }
        @Override public List<Checkpoint> recentCheckpoints(String sid) {
            if (failRead) throw new IllegalStateException("DB unavailable");
            return checkpoints.getOrDefault(sid, new TreeMap<>()).descendingMap().values().stream().limit(3).toList();
        }
        @Override public List<Checkpoint> lockCheckpoints(String sid) { locked(sid); return recentCheckpoints(sid); }
        @Override public int insertCheckpoint(String sid, Checkpoint checkpoint) {
            locked(sid);
            if (rejectInsert) return 0;
            if (checkpoints.computeIfAbsent(sid, ignored -> new TreeMap<>()).putIfAbsent(checkpoint.version(), checkpoint) != null) {
                throw new IllegalStateException("duplicate checkpoint");
            }
            return 1;
        }
        @Override public int pruneCheckpoints(String sid, long oldestVersion) {
            locked(sid);
            if (failPrune) throw new IllegalStateException("prune failed");
            var old = checkpoints.get(sid).headMap(oldestVersion, false);
            int count = old.size();
            old.clear();
            return count;
        }
    }
}
