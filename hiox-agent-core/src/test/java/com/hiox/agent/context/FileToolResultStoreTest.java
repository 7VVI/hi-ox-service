package com.hiox.agent.context;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FileToolResultStoreTest {
    @TempDir Path directory;
    private final ToolResultStoreTest.MutableClock clock = new ToolResultStoreTest.MutableClock();

    private FileToolResultStore store(Path base, long maxBytes, int maxEntryBytes) {
        return new FileToolResultStore(base, Duration.ofSeconds(10), maxBytes, maxEntryBytes, clock);
    }

    @Test
    void restartRestoresPagesButDoesNotResetTtl() throws Exception {
        Path base = directory.resolve("store");
        var first = store(base, 1000, 100);
        var reference = first.put("s", "persisted").orElseThrow();
        Path file = onlyFile(base);
        var modifiedAt = Files.getLastModifiedTime(file);
        clock.advance(9000);
        var restarted = store(base, 1000, 100);
        assertEquals("sist", restarted.read("s", reference.id(), 3, 4).orElseThrow().content());
        assertEquals(reference, restarted.put("s", "persisted").orElseThrow());
        assertEquals(modifiedAt, Files.getLastModifiedTime(file));
        clock.advance(1000);
        var expired = store(base, 1000, 100);
        assertTrue(expired.read("s", reference.id(), 0, 1).isEmpty());
        assertTrue(files(base).isEmpty());
    }

    @Test
    void startupEnforcesReducedDiskAndEntryQuotasAndDeletesOrphanTemporaryFiles() throws Exception {
        Path base = directory.resolve("store");
        var initial = store(base, 1000, 100);
        var oldest = initial.put("s", "a").orElseThrow();
        clock.advance(1);
        var middle = initial.put("s", "b").orElseThrow();
        clock.advance(1);
        var newest = initial.put("s", "c").orElseThrow();
        Files.writeString(base.resolve(".tool-result-abandoned.tmp"), "partial");
        var reduced = store(base, 50, 100);
        assertTrue(reduced.read("s", oldest.id(), 0, 1).isEmpty());
        assertEquals("b", reduced.read("s", middle.id(), 0, 1).orElseThrow().content());
        assertEquals("c", reduced.read("s", newest.id(), 0, 1).orElseThrow().content());
        assertEquals(2, files(base).size());
        assertEquals(50, totalSize(base));
        assertTrue(reduced.put("s", "d").isEmpty());

        Path secondBase = directory.resolve("entry-limit");
        store(secondBase, 1000, 100).put("s", "oversized").orElseThrow();
        var smallerEntryLimit = store(secondBase, 1000, 1);
        assertTrue(files(secondBase).isEmpty());
        assertTrue(smallerEntryLimit.put("s", "x").isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"truncated", "checksum", "utf8", "metadata", "oversized"})
    void corruptedFilesNeverReturnPartialPagesOrFakeReferences(String corruption) throws Exception {
        Path base = directory.resolve("store");
        var store = store(base, 1000, 100);
        var reference = store.put("s", "abcdef").orElseThrow();
        Path file = onlyFile(base);
        byte[] bytes = Files.readAllBytes(file);
        switch (corruption) {
            case "truncated" -> bytes = new byte[] {1, 2};
            case "checksum" -> bytes[bytes.length - 1] = 'z';
            case "utf8" -> bytes[bytes.length - 1] = (byte) 0xff;
            case "metadata" -> ByteBuffer.wrap(bytes).putInt(12, Integer.MAX_VALUE);
            case "oversized" -> bytes = new byte[10_000];
            default -> fail("Unknown test corruption");
        }
        Files.write(file, bytes);
        // 即使第一页没被改，页尾之外的篡改也必须被发现。
        assertTrue(store.put("s", "abcdef").isEmpty());
        assertTrue(store.read("s", reference.id(), 0, 1).isEmpty());
        assertTrue(files(base).isEmpty());
        assertEquals(reference, store.put("s", "abcdef").orElseThrow());
    }

    @Test
    void startupRemovesCorruptFilesAndExplicitCleanupReclaimsExpiredEntries() throws Exception {
        Path base = directory.resolve("store");
        var initial = store(base, 1000, 100);
        var reference = initial.put("s", "abcdef").orElseThrow();
        Path file = onlyFile(base);
        Files.write(file, new byte[] {'x'}, StandardOpenOption.APPEND);
        var restarted = store(base, 1000, 100);
        assertTrue(restarted.read("s", reference.id(), 0, 1).isEmpty());
        assertTrue(files(base).isEmpty());
        restarted.put("s", "fresh").orElseThrow();
        clock.advance(10_000);
        restarted.cleanup();
        assertTrue(files(base).isEmpty());
    }

    @Test
    void startupAndWritesRespectIndependentHardFileCountCap() throws Exception {
        Path base = directory.resolve("store");
        var initial = store(base, Long.MAX_VALUE, 1);
        var reference = initial.put("seed", "").orElseThrow();
        byte[] encoded = Files.readAllBytes(onlyFile(base));
        Files.delete(onlyFile(base));
        for (int i = 0; i <= InMemoryToolResultStore.MAX_ENTRIES; i++) {
            String sessionHash = InMemoryToolResultStore.sessionKey("s" + i);
            Files.write(base.resolve(sessionHash + "-" + reference.id() + ".tr"), encoded);
        }
        var restarted = store(base, Long.MAX_VALUE, 1);
        assertEquals(InMemoryToolResultStore.MAX_ENTRIES, files(base).size());
        assertTrue(restarted.put("new-session", "").isEmpty());
        assertEquals(InMemoryToolResultStore.MAX_ENTRIES * 24L, totalSize(base));
    }

    @Test
    void writeThatOutlivesTtlDoesNotPublishAnExpiredReference() throws Exception {
        Path base = directory.resolve("store");
        var advancingClock = new java.time.Clock() {
            private long time = clock.millis();
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public java.time.Instant instant() { return java.time.Instant.ofEpochMilli(millis()); }
            @Override public long millis() {
                long now = time;
                time += 10_000;
                return now;
            }
        };
        var store = new FileToolResultStore(base, Duration.ofSeconds(10), 1000, 100, advancingClock);
        assertTrue(store.put("s", "payload").isEmpty());
        assertTrue(files(base).isEmpty());
    }

    @Test
    void deletedFileCannotBeReusedAsAnIdempotentReference() throws Exception {
        Path base = directory.resolve("store");
        var store = store(base, 100, 10);
        store.put("s", "payload").orElseThrow();
        Files.delete(onlyFile(base));
        assertTrue(store.put("s", "payload").isEmpty());
        assertTrue(store.put("s", "payload").isPresent());
    }

    @Test
    void largeUtf8ResultSupportsLatePagesAndHardPageCap() {
        String content = "测绘数据abc\uD83D\uDE80".repeat(100_000);
        var store = store(directory.resolve("store"), 8_000_000, 7_000_000);
        var reference = store.put("s", content).orElseThrow();
        int offset = content.length() - 5000;
        var slice = store.read("s", reference.id(), offset, Integer.MAX_VALUE).orElseThrow();
        assertEquals(content.substring(offset, offset + 4096), slice.content());
        assertEquals(offset, slice.offset());
        assertEquals(content.length(), slice.totalChars());
        assertEquals(content.substring(content.length() - 17), store.read("s", reference.id(),
                content.length() - 17, 4096).orElseThrow().content());
    }

    @Test
    void ioFailuresAreFailClosedAndDoNotReturnReferences() throws Exception {
        Path notDirectory = directory.resolve("file");
        Files.writeString(notDirectory, "not a directory");
        var broken = store(notDirectory, 1000, 100);
        assertTrue(broken.put("s", "secret").isEmpty());
        assertTrue(broken.read("s", "a".repeat(64), 0, 1).isEmpty());
        assertDoesNotThrow(broken::cleanup);
        assertEquals("not a directory", Files.readString(notDirectory));

        Path removed = directory.resolve("removed");
        var removedStore = store(removed, 1000, 100);
        Files.delete(removed);
        assertTrue(removedStore.put("s", "secret").isEmpty());
        assertDoesNotThrow(removedStore::cleanup);
    }

    @Test
    void unexpectedFilesDisableStorageWithoutDeletingForeignData() throws Exception {
        Path base = directory.resolve("store");
        Files.createDirectory(base);
        Path foreign = base.resolve("not-owned.txt");
        Files.writeString(foreign, "retain me");
        var store = store(base, 1, 1);
        assertTrue(store.put("s", "x").isEmpty());
        assertEquals("retain me", Files.readString(foreign));
        Files.delete(foreign);
        store.cleanup();
        assertTrue(store.put("s", "x").isEmpty()); // 1-byte quota cannot hold even the header
    }

    @Test
    void absoluteAndRelativePathReferencesCannotReadSiblingFiles() throws Exception {
        Path outside = directory.resolve("secret.txt");
        Files.writeString(outside, "must stay private");
        Path base = directory.resolve("store");
        var store = store(base, 1000, 100);
        for (String path : List.of(outside.toString(), "../secret.txt", "..\\secret.txt", "file://" + outside)) {
            assertTrue(store.read("s", path, 0, 100).isEmpty());
        }
        var reference = store.put("../../secret.txt", "scoped").orElseThrow();
        assertEquals("scoped", store.read("../../secret.txt", reference.id(), 0, 100).orElseThrow().content());
        assertEquals("must stay private", Files.readString(outside));
        assertEquals(base, onlyFile(base).getParent());
    }

    @Test
    void resultSymlinkIsNeverFollowedAndOutsideTargetIsNotDeleted() throws Exception {
        Path base = directory.resolve("store");
        var store = store(base, 1000, 100);
        var reference = store.put("s", "payload").orElseThrow();
        Path file = onlyFile(base);
        Path outside = directory.resolve("outside.tr");
        Files.move(file, outside);
        symlink(file, outside);
        assertTrue(store.read("s", reference.id(), 0, 100).isEmpty());
        assertTrue(Files.exists(outside));
        assertFalse(Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS));
        symlink(file, outside);
        var restarted = store(base, 1000, 100);
        assertTrue(restarted.read("s", reference.id(), 0, 1).isEmpty());
        assertTrue(Files.exists(outside));
        assertTrue(files(base).isEmpty());
    }

    @Test
    void symlinkBaseAndAncestorAreRejectedAtStartup() throws Exception {
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Path link = directory.resolve("link");
        symlink(link, outside);
        assertTrue(store(link, 1000, 100).put("s", "payload").isEmpty());
        assertTrue(store(link.resolve("child"), 1000, 100).put("s", "payload").isEmpty());
        assertTrue(files(outside).isEmpty());
    }

    @Test
    void replacingBaseWithSymlinkAfterStartupCannotRedirectReadsOrWrites() throws Exception {
        Path base = directory.resolve("store");
        var store = store(base, 1000, 100);
        var reference = store.put("s", "payload").orElseThrow();
        Path moved = directory.resolve("moved");
        Files.move(base, moved);
        symlink(base, moved);
        assertTrue(store.read("s", reference.id(), 0, 100).isEmpty());
        assertTrue(store.put("s", "new").isEmpty());
        assertDoesNotThrow(store::cleanup);
        assertEquals(1, files(moved).size());
    }

    private static void symlink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            assumeTrue(false, "Host does not permit symlinks: " + e.getClass().getSimpleName());
        }
    }

    private static List<Path> files(Path base) throws IOException {
        try (var stream = Files.list(base)) { return stream.toList(); }
    }

    private static Path onlyFile(Path base) throws IOException {
        List<Path> files = files(base);
        assertEquals(1, files.size());
        return files.getFirst();
    }

    private static long totalSize(Path base) throws IOException {
        long total = 0;
        for (Path file : files(base)) total += Files.size(file);
        return total;
    }
}
