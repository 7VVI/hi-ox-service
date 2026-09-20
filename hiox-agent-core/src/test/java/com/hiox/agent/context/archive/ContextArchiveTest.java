package com.hiox.agent.context.archive;

import com.hiox.agent.context.archive.ContextArchive.Checkpoint;
import com.hiox.agent.context.archive.ContextArchive.Turn;
import com.hiox.common.Json;
import com.hiox.model.chat.AgentMessage;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ContextArchiveTest {
    private static final String DIGEST = "ab".repeat(32);
    @TempDir Path root;

    private ContextArchive archive(boolean file) {
        return file ? new FileContextArchive(root) : new InMemoryContextArchive();
    }

    private static Turn turn(long seq) {
        return new Turn(seq, "完整用户原文 " + seq, "完整助手原文 " + seq,
                List.of(AgentMessage.assistantWithTools("调用", List.of(new AgentMessage.ToolUse("call", "search", "{}"))),
                        AgentMessage.tool("call", "完整工具结果")));
    }

    private static Checkpoint checkpoint(long version, long through) {
        return Checkpoint.create(version, through, "目标\n决策\n待办\n引用 " + through, DIGEST);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void immutableIdempotentTurnsAndSessionIsolation(boolean file) {
        ContextArchive archive = archive(file);
        for (String sid : List.of("safe", "Safe", "safe ", "../victim", "../../outside/evil", "会话")) {
            archive.append(sid, turn(1));
            archive.append(sid, turn(1));
            assertEquals(List.of(turn(1)), archive.read(sid, 0, 50));
            assertThrows(IllegalStateException.class,
                    () -> archive.append(sid, new Turn(1, "changed", "a", List.of())));
            assertThrows(IllegalStateException.class,
                    () -> archive.append(sid, new Turn(1, turn(1).user(), turn(1).assistant(), List.of())));
        }
        archive.supersede("safe", 1);
        assertEquals(List.of(), archive.read("safe", 0, 50));
        assertEquals(List.of(turn(1)), archive.read("Safe", 0, 50));
        assertEquals(List.of(), archive.read("missing", 0, 50));
        assertTrue(archive.latest("missing").isEmpty());
        assertTrue(archive.commit("Safe", 0, checkpoint(1, 1)));
        assertTrue(archive.latest("safe").isEmpty());
        if (file) {
            try (var children = Files.list(root)) {
                assertTrue(children.allMatch(path -> path.getFileName().toString().matches("[a-f0-9]{64}")));
            } catch (IOException failure) {
                fail(failure);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void paginationActiveOnlyAndNoTwelveTurnTruncation(boolean file) {
        ContextArchive archive = archive(file);
        for (int i = 140; i >= 1; i--) archive.append("s", turn(i));
        archive.supersede("s", 3);
        archive.supersede("s", 51);
        archive.supersede("s", 51);
        archive.supersede("s", 999);
        archive.append("s", turn(51)); // 不重新激活。
        assertEquals(List.of(turn(1), turn(2), turn(4)), archive.read("s", 0, 3));
        assertEquals(List.of(turn(52)), archive.read("s", 50, 1));
        List<Turn> all = new ArrayList<>();
        long after = 0;
        while (true) {
            List<Turn> page = archive.read("s", after, 50);
            if (page.isEmpty()) break;
            all.addAll(page);
            after = page.getLast().turnSeq();
        }
        assertEquals(138, all.size());
        assertEquals(turn(140), all.getLast());
        assertEquals(List.of(), archive.read("s", Long.MAX_VALUE, 1));
        for (int invalid : new int[]{-1, 0, 51, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> archive.read("s", 0, invalid));
        }
        assertThrows(IllegalStateException.class,
                () -> archive.append("s", new Turn(51, "edited inactive raw", "", List.of())));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void casRequiresValidCheckpointAndExistingActiveBoundary(boolean file) {
        ContextArchive archive = archive(file);
        assertFalse(archive.commit("s", 0, checkpoint(1, 1)));
        archive.append("other", turn(1));
        assertFalse(archive.commit("s", 0, checkpoint(1, 1)));
        archive.append("s", turn(1));
        archive.append("s", turn(5));
        assertFalse(archive.commit("s", 0, checkpoint(1, 3))); // 不能以最大序号代替边界存在校验。
        assertFalse(archive.commit("s", 0, checkpoint(2, 1)));
        assertFalse(archive.commit("s", -1, checkpoint(1, 1)));
        assertFalse(archive.commit("s", 0, null));
        assertFalse(archive.commit("s", 0, new Checkpoint(1, 1, "forged", DIGEST, DIGEST)));
        assertTrue(archive.commit("s", 0, checkpoint(1, 1))); // 允许压缩前缀，而非强制覆盖最近轮。
        assertFalse(archive.commit("s", 0, checkpoint(1, 5)));
        assertFalse(archive.commit("s", 1, checkpoint(2, 1)));
        archive.supersede("s", 5);
        assertFalse(archive.commit("s", 1, checkpoint(2, 5)));
        archive.append("s", turn(6));
        assertTrue(archive.commit("s", 1, checkpoint(2, 6)));
        assertEquals(checkpoint(2, 6), archive.latest("s").orElseThrow());
        assertFalse(archive.commit("s", Long.MAX_VALUE, checkpoint(3, 6)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesLargeRawAndSupportsZeroBoundary(boolean file) {
        ContextArchive archive = archive(file);
        String original = "完整原文\n".repeat(20_000);
        Turn raw = new Turn(0, original, original, List.of(AgentMessage.tool("id", original)));
        archive.append("s", raw);
        assertTrue(archive.commit("s", 0, checkpoint(1, 0)));
        if (file) archive = new FileContextArchive(root);
        assertEquals(List.of(raw), archive.read("s", -1, 1));
        assertEquals(checkpoint(1, 0), archive.latest("s").orElseThrow());
    }

    @Test
    void checkpointChecksumBindsAllFieldsAndRejectsUntrustedData() {
        Checkpoint good = checkpoint(1, 2);
        assertTrue(good.valid());
        assertEquals(good, checkpoint(1, 2));
        assertFalse(new Checkpoint(2, 2, good.summary(), DIGEST, good.checksum()).valid());
        assertFalse(new Checkpoint(1, 3, good.summary(), DIGEST, good.checksum()).valid());
        assertFalse(new Checkpoint(1, 2, good.summary() + "!", DIGEST, good.checksum()).valid());
        assertFalse(new Checkpoint(1, 2, good.summary(), "cd".repeat(32), good.checksum()).valid());
        assertFalse(new Checkpoint(0, 0, null, null, null).valid());
        assertFalse(new Checkpoint(1, 0, "", DIGEST, "not-hex").valid());
        assertFalse(new Checkpoint(1, 0, "", "z".repeat(64), DIGEST).valid());
        assertTrue(Checkpoint.create(1, 0, "", "AB".repeat(32)).valid());
        assertThrows(IllegalArgumentException.class, () -> Checkpoint.create(0, 0, "", DIGEST));
        assertThrows(IllegalArgumentException.class, () -> Checkpoint.create(1, -1, "", DIGEST));
        assertThrows(IllegalArgumentException.class, () -> Checkpoint.create(1, 0, null, DIGEST));
        assertThrows(IllegalArgumentException.class, () -> Checkpoint.create(1, 0, "", "abc"));
        assertThrows(IllegalArgumentException.class, () -> Checkpoint.create(1, 0, "\ud800", DIGEST));
        assertFalse(new Checkpoint(1, 0, "\ud800", DIGEST, good.checksum()).valid());
    }

    @Test
    void turnCopiesNestedMutableLists() {
        List<String> images = new ArrayList<>(List.of("image"));
        List<AgentMessage.ToolUse> tools = new ArrayList<>(List.of(new AgentMessage.ToolUse("id", "name", "{}")));
        List<AgentMessage> messages = new ArrayList<>(List.of(new AgentMessage(AgentMessage.Role.ASSISTANT,
                "text", images, tools, null)));
        Turn turn = new Turn(1, "user", "assistant", messages);
        images.clear();
        tools.clear();
        messages.clear();
        assertEquals(1, turn.messages().getFirst().imageUrls().size());
        assertEquals(1, turn.messages().getFirst().toolUses().size());
        assertThrows(UnsupportedOperationException.class, () -> turn.messages().clear());
        assertThrows(UnsupportedOperationException.class, () -> turn.messages().getFirst().imageUrls().clear());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retainsThreeCheckpointsAndFallsBackButCannotOverwriteCorruptHead(boolean file) throws Exception {
        ContextArchive archive = archive(file);
        for (int v = 1; v <= 5; v++) {
            archive.append("s", turn(v));
            assertTrue(archive.commit("s", v - 1, checkpoint(v, v)));
        }
        if (file) {
            Path directory = sessionDirectory("s");
            assertFalse(Files.exists(checkpointPath(directory, 1)));
            assertFalse(Files.exists(checkpointPath(directory, 2)));
        } else {
            assertEquals(List.of(3L, 4L, 5L), List.copyOf(memoryCheckpoints(archive).keySet()));
        }
        corrupt(archive, 5, file);
        assertEquals(checkpoint(4, 4), archive.latest("s").orElseThrow());
        archive.append("s", turn(6));
        assertThrows(IllegalStateException.class, () -> archive.commit("s", 4, checkpoint(5, 6)));
        assertThrows(IllegalStateException.class, () -> archive.commit("s", 5, checkpoint(6, 6)));
        corrupt(archive, 4, file);
        assertEquals(checkpoint(3, 3), archive.latest("s").orElseThrow());
        corrupt(archive, 3, file);
        assertTrue(archive.latest("s").isEmpty());
        assertThrows(IllegalStateException.class, () -> archive.commit("s", 0, checkpoint(1, 6)));
        assertEquals(6, archive.read("s", 0, 50).size());
    }

    @Test
    void restartKeepsInactiveRawAndIgnoresUnrelatedFiles() throws Exception {
        FileContextArchive archive = new FileContextArchive(root);
        archive.append("s", turn(1));
        Path directory = sessionDirectory("s");
        Path raw = directory.resolve("00000000000000000001.turn.json");
        byte[] original = Files.readAllBytes(raw);
        Files.writeString(directory.resolve("notes.txt"), "do not delete");
        Files.writeString(directory.resolve("00000000000000000001.other.json"), "unrelated");
        for (int seq = 1; seq <= 4; seq++) {
            archive.append("s", turn(seq));
            assertTrue(archive.commit("s", seq - 1, checkpoint(seq, seq)));
        }
        archive.supersede("s", 1);
        FileContextArchive restarted = new FileContextArchive(root);
        restarted.append("s", turn(1));
        assertEquals(List.of(turn(2), turn(3), turn(4)), restarted.read("s", 0, 50));
        assertEquals(checkpoint(4, 4), restarted.latest("s").orElseThrow());
        assertArrayEquals(original, Files.readAllBytes(raw));
        assertTrue(Files.exists(directory.resolve("00000000000000000001.inactive")));
        assertEquals("do not delete", Files.readString(directory.resolve("notes.txt")));
        assertTrue(Files.exists(directory.resolve("00000000000000000001.other.json")));
        Files.writeString(checkpointPath(directory, 4), "{truncated");
        assertEquals(checkpoint(3, 3), new FileContextArchive(root).latest("s").orElseThrow());
        assertThrows(IllegalStateException.class, () -> restarted.commit("s", 3, checkpoint(4, 4)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentCasHasOneWinnerAcrossInstances(boolean file) throws Exception {
        ContextArchive first = archive(file);
        ContextArchive second = file ? new FileContextArchive(root) : first;
        first.append("s", turn(1));
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> { start.await(); return first.commit("s", 0, checkpoint(1, 1)); });
            var b = executor.submit(() -> { start.await(); return second.commit("s", 0, checkpoint(1, 1)); });
            start.countDown();
            assertNotEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void rejectsSymlinkRootsSessionsAndRawFiles() throws Exception {
        Path real = Files.createDirectory(root.resolve("real"));
        Path link = root.resolve("link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assumptions.abort("Symlink creation unavailable on this platform");
        }
        assertThrows(UncheckedIOException.class, () -> new FileContextArchive(link));
        assertThrows(UncheckedIOException.class, () -> new FileContextArchive(link.resolve("child")));
        FileContextArchive archive = new FileContextArchive(root);
        Path session = sessionDirectory("s");
        Files.createSymbolicLink(session, real);
        assertThrows(UncheckedIOException.class, () -> archive.append("s", turn(1)));
        Files.delete(session);
        archive.append("s", turn(1));
        Path raw = session.resolve("00000000000000000001.turn.json");
        Files.delete(raw);
        Path outside = real.resolve("outside.json");
        Files.writeString(outside, Json.toJson(turn(1)));
        Files.createSymbolicLink(raw, outside);
        assertThrows(UncheckedIOException.class, () -> archive.read("s", 0, 1));
        assertThrows(UncheckedIOException.class, () -> archive.supersede("s", 1));
        assertTrue(Files.exists(outside));
    }

    @Test
    void filePaginationDoesNotDeserializeUnrelatedHistoricalRaw() throws Exception {
        FileContextArchive archive = new FileContextArchive(root);
        archive.append("s", turn(1));
        archive.append("s", turn(2));
        Files.writeString(sessionDirectory("s").resolve("00000000000000000002.turn.json"), "{broken");
        assertEquals(List.of(turn(1)), archive.read("s", 0, 1));
        assertThrows(UncheckedIOException.class, () -> archive.read("s", 1, 1));
        assertThrows(UncheckedIOException.class, () -> archive.commit("s", 0, checkpoint(1, 2)));
        assertTrue(archive.latest("s").isEmpty());
    }

    @Test
    void fileStorageFailuresNeverReportSuccessfulCommit() throws Exception {
        FileContextArchive archive = new FileContextArchive(root);
        archive.append("s", turn(1));
        Files.createDirectory(checkpointPath(sessionDirectory("s"), 1));
        assertThrows(UncheckedIOException.class, () -> archive.commit("s", 0, checkpoint(1, 1)));
        assertThrows(UncheckedIOException.class, () -> new FileContextArchive(root.resolve("..")));
        assertThrows(IllegalArgumentException.class, () -> archive.read("\ud800", 0, 1));
    }

    private Path sessionDirectory(String session) throws Exception {
        return root.resolve(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(session.getBytes(StandardCharsets.UTF_8))));
    }

    private static Path checkpointPath(Path directory, long version) {
        return directory.resolve(String.format(java.util.Locale.ROOT, "%020d.checkpoint.json", version));
    }

    private void corrupt(ContextArchive archive, long version, boolean file) throws Exception {
        Checkpoint bad = new Checkpoint(version, version, "tampered", DIGEST, checkpoint(version, version).checksum());
        if (file) Files.writeString(checkpointPath(sessionDirectory("s"), version), Json.toJson(bad));
        else memoryCheckpoints(archive).put(version, bad);
    }

    @SuppressWarnings("unchecked")
    private static NavigableMap<Long, Checkpoint> memoryCheckpoints(ContextArchive archive) throws Exception {
        var sessionsField = InMemoryContextArchive.class.getDeclaredField("sessions");
        sessionsField.setAccessible(true);
        Object session = ((Map<String, ?>) sessionsField.get(archive)).get("s");
        var checkpointsField = session.getClass().getDeclaredField("checkpoints");
        checkpointsField.setAccessible(true);
        return (NavigableMap<Long, Checkpoint>) checkpointsField.get(session);
    }
}
