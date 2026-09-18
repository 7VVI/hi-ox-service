package com.hiox.agent.context;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 两个适配器必须满足同一端口契约；时间推进不依赖 sleep。 */
class ToolResultStoreTest {
    @TempDir Path directory;
    private final MutableClock clock = new MutableClock();

    private ToolResultStore store(boolean file, long maxBytes, int maxEntryBytes) {
        return file ? new FileToolResultStore(directory, Duration.ofSeconds(10), maxBytes, maxEntryBytes, clock)
                : new InMemoryToolResultStore(Duration.ofSeconds(10), maxBytes, maxEntryBytes, clock);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sha256ReferenceAndUnicodePagesAreExactAndSessionScoped(boolean file) throws Exception {
        ToolResultStore store = store(file, 100_000, 50_000);
        String content = "测绘<&>\"'\n\r\t\uD83D\uDE80abc".repeat(600);
        var reference = store.put("session-a", content).orElseThrow();
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(StandardCharsets.UTF_8))), reference.id());
        assertEquals(content.length(), reference.totalChars());
        var page = store.read("session-a", reference.id(), 19, 41).orElseThrow();
        assertEquals(new ToolResultStore.Slice(content.substring(19, 60), 19, content.length()), page);
        assertEquals(content.substring(100, 4196), store.read("session-a", reference.id(), 100,
                Integer.MAX_VALUE).orElseThrow().content());
        assertTrue(store.read("session-b", reference.id(), 0, 100).isEmpty());
        assertEquals(reference, store.put("session-b", content).orElseThrow());
        assertEquals(content.substring(0, 100), store.read("session-b", reference.id(), 0, 100)
                .orElseThrow().content());
        assertEquals("", store.read("session-a", reference.id(), content.length(), 1).orElseThrow().content());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidInputAndTraversalNeverResolveFiles(boolean file) {
        ToolResultStore store = store(file, 10_000, 1000);
        var reference = store.put("../../outside", "isolated").orElseThrow();
        assertEquals("isolated", store.read("../../outside", reference.id(), 0, 20).orElseThrow().content());
        assertTrue(store.read("outside", reference.id(), 0, 20).isEmpty());
        for (String id : List.of("../secret", "C:\\secret.txt", "/etc/passwd", "a".repeat(63),
                "A".repeat(64), "f".repeat(64), reference.id() + ".tr", "..\\secret")) {
            assertTrue(store.read("../../outside", id, 0, 20).isEmpty(), id);
        }
        assertTrue(store.put(null, "x").isEmpty());
        assertTrue(store.put(" ", "x").isEmpty());
        assertTrue(store.put("x".repeat(4097), "x").isEmpty());
        assertTrue(store.put("s", null).isEmpty());
        assertTrue(store.put("s", "\uD800").isEmpty());
        assertTrue(store.put("s", "\uDC00").isEmpty());
        assertTrue(store.read(null, reference.id(), 0, 1).isEmpty());
        assertTrue(store.read("../../outside", null, 0, 1).isEmpty());
        assertTrue(store.read("../../outside", reference.id(), -1, 1).isEmpty());
        assertTrue(store.read("../../outside", reference.id(), 0, 0).isEmpty());
        assertTrue(store.read("../../outside", reference.id(), 0, -1).isEmpty());
        assertTrue(store.read("../../outside", reference.id(), 9, 1).isEmpty());
        assertTrue(store.read("../../outside", reference.id(), Integer.MAX_VALUE, Integer.MAX_VALUE).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void duplicatePutAndReadsDoNotExtendTtlAndCleanupReclaimsQuota(boolean file) {
        ToolResultStore store = store(file, 30, 6);
        var reference = store.put("s", "123456").orElseThrow();
        clock.advance(9000);
        assertEquals(reference, store.put("s", "123456").orElseThrow());
        assertEquals("12", store.read("s", reference.id(), 0, 2).orElseThrow().content());
        clock.advance(1000);
        assertTrue(store.read("s", reference.id(), 0, 1).isEmpty());
        assertTrue(store.put("s", "abcdef").isPresent());
        clock.advance(10_000);
        store.cleanup();
        assertTrue(store.put("other", "123456").isPresent());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void byteQuotaAndSingleEntryLimitIncludeUtf8AndMetadata(boolean file) {
        ToolResultStore store = store(file, 60, 6);
        var reference = store.put("s", "测绘").orElseThrow(); // UTF-8: 6 bytes + 24 header
        assertEquals(reference, store.put("s", "测绘").orElseThrow());
        assertTrue(store.put("other", "测绘").isPresent());
        assertTrue(store.put("third", "x").isEmpty());
        assertTrue(store.put("s", "测绘图").isEmpty());
        assertTrue(store.put("s", "1234567").isEmpty());
        assertEquals("测绘", store.read("s", reference.id(), 0, 4096).orElseThrow().content());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyEntriesStillConsumeQuotaAndBoundFileCount(boolean file) throws Exception {
        ToolResultStore store = store(file, 96, 1);
        for (int i = 0; i < 4; i++) {
            var reference = store.put("s" + i, "").orElseThrow();
            assertEquals(0, reference.totalChars());
            assertEquals("", store.read("s" + i, reference.id(), 0, 1).orElseThrow().content());
        }
        assertTrue(store.put("s4", "").isEmpty());
        if (file) {
            try (var files = Files.list(directory)) {
                var paths = files.toList();
                assertEquals(4, paths.size());
                assertEquals(96, paths.stream().mapToLong(path -> {
                    try { return Files.size(path); } catch (Exception e) { throw new AssertionError(e); }
                }).sum());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentDuplicatePutReadAndCleanupRemainIdempotent(boolean file) throws Exception {
        ToolResultStore store = store(file, 31, 7);
        var start = new CountDownLatch(1);
        var references = new ArrayList<Future<ToolResultStore.Reference>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 32; i++) {
                references.add(executor.submit(() -> {
                    start.await();
                    var reference = store.put("s", "payload").orElseThrow();
                    store.cleanup();
                    assertEquals("ayl", store.read("s", reference.id(), 1, 3).orElseThrow().content());
                    return reference;
                }));
            }
            start.countDown();
            var expected = references.getFirst().get(20, TimeUnit.SECONDS);
            for (var future : references) assertEquals(expected, future.get(20, TimeUnit.SECONDS));
        }
        assertTrue(store.put("other", "payload").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentDifferentSessionsCannotOverrunQuota(boolean file) throws Exception {
        ToolResultStore store = store(file, 4 * 25, 1);
        var start = new CountDownLatch(1);
        var writes = new ArrayList<Future<Boolean>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 32; i++) {
                String sessionId = "s" + i;
                writes.add(executor.submit(() -> {
                    start.await();
                    return store.put(sessionId, "x").isPresent();
                }));
            }
            start.countDown();
            int successes = 0;
            for (var future : writes) if (future.get(20, TimeUnit.SECONDS)) successes++;
            assertEquals(4, successes);
        }
        if (file) {
            try (var files = Files.list(directory)) { assertEquals(4, files.count()); }
        }
    }

    @Test
    void memoryHasAnIndependentHardEntryCap() {
        var store = new InMemoryToolResultStore(Duration.ofDays(1), Long.MAX_VALUE, 1, clock);
        for (int i = 0; i < InMemoryToolResultStore.MAX_ENTRIES; i++) {
            assertTrue(store.put("s" + i, "").isPresent());
        }
        assertTrue(store.put("overflow", "").isEmpty());
        assertTrue(store.put("s0", "").isPresent());
    }

    @Test
    void invalidConfigurationIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new InMemoryToolResultStore(Duration.ZERO, 100, 10));
        assertThrows(IllegalArgumentException.class, () -> new InMemoryToolResultStore(Duration.ofSeconds(1), 0, 10));
        assertThrows(IllegalArgumentException.class, () -> new InMemoryToolResultStore(Duration.ofSeconds(1), 100, 0));
        assertThrows(IllegalArgumentException.class, () -> new FileToolResultStore(directory, Duration.ofNanos(1), 100, 10));
        assertThrows(IllegalArgumentException.class, () -> new FileToolResultStore(directory, Duration.ofSeconds(1), -1, 10));
        assertThrows(IllegalArgumentException.class, () -> new FileToolResultStore(directory, Duration.ofSeconds(1), 100, -1));
    }

    static final class MutableClock extends Clock {
        private long millis = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
        void advance(long amount) { millis += amount; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        @Override public long millis() { return millis; }
    }
}
