package com.hiox.agent.context;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.hiox.agent.context.InMemoryToolResultStore.*;

/** 仅限本地单实例；专用目录及其父目录不得允许不可信用户写入或替换，不支持跨进程共享。 */
public final class FileToolResultStore implements ToolResultStore {
    private static final Logger log = LoggerFactory.getLogger(FileToolResultStore.class);
    private static final int MAGIC = 0x48545231; // HTR1
    private static final String TEMP_PREFIX = ".tool-result-";

    private final Path baseDir;
    private final long ttlMillis;
    private final long maxBytes;
    private final int maxEntryBytes;
    private final Clock clock;
    private final Map<String, Entry> entries = new HashMap<>();
    private Object directoryKey;
    private boolean initialized;
    private boolean available;
    private long usedBytes;
    private int fileCount;

    private record Entry(String filename, long createdAt, int totalChars, int payloadBytes) {
        long storedBytes() { return HEADER_BYTES + (long) payloadBytes; }
        String id() { return filename.substring(65, 129); }
    }

    public FileToolResultStore(Path baseDir, Duration ttl, long maxBytes, int maxEntryBytes) {
        this(baseDir, ttl, maxBytes, maxEntryBytes, Clock.systemUTC());
    }

    FileToolResultStore(Path baseDir, Duration ttl, long maxBytes, int maxEntryBytes, Clock clock) {
        this.baseDir = Objects.requireNonNull(baseDir, "baseDir").toAbsolutePath();
        this.ttlMillis = validateLimits(ttl, maxBytes, maxEntryBytes);
        this.maxBytes = maxBytes;
        this.maxEntryBytes = maxEntryBytes;
        this.clock = Objects.requireNonNull(clock, "clock");
        try {
            checkDirectories(true);
            directoryKey = attributes(this.baseDir).fileKey();
            initialized = true;
            cleanup();
        } catch (IOException | RuntimeException e) {
            fail("初始化", e);
        }
    }

    @Override
    public synchronized Optional<Reference> put(String sessionId, String content) {
        String session = sessionKey(sessionId);
        if (!available || session == null || maxBytes < HEADER_BYTES) return Optional.empty();
        byte[] bytes = encode(content, (int) Math.min(maxEntryBytes, maxBytes - HEADER_BYTES));
        if (bytes == null) return Optional.empty();
        String id = digest(bytes);
        String filename = session + "-" + id + ".tr";
        Path temporary = baseDir.resolve(TEMP_PREFIX + UUID.randomUUID() + ".tmp");
        long size = HEADER_BYTES + (long) bytes.length;
        boolean reserved = false;
        boolean created = false;
        try {
            ensureDirectory();
            purgeExpired();
            Entry existing = entries.get(filename);
            if (existing != null) {
                // 仅在文件仍然完整且未过期时重用，不能为丢失/损坏文件伪造引用。
                return read(sessionId, id, 0, 1).map(slice -> new Reference(id, slice.totalChars()));
            }
            if (fileCount >= MAX_ENTRIES || size > maxBytes - usedBytes) return Optional.empty();
            Path target = baseDir.resolve(filename);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
            usedBytes += size;
            fileCount++;
            reserved = true;
            Entry entry = new Entry(filename, clock.millis(), content.length(), bytes.length);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                created = true;
                ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
                header.putInt(MAGIC).putLong(entry.createdAt()).putInt(entry.totalChars())
                        .putLong(entry.payloadBytes()).flip();
                writeFully(channel, header);
                writeFully(channel, ByteBuffer.wrap(bytes));
                channel.force(true);
            }
            ensureDirectory();
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            entries.put(filename, entry);
            reserved = false; // 已发布文件由 entries 记账，不再按临时文件回滚。
            if (expired(entry.createdAt(), clock.millis(), ttlMillis)) {
                discard(entry);
                return Optional.empty();
            }
            return Optional.of(new Reference(id, content.length()));
        } catch (IOException | RuntimeException e) {
            logFailure("写入", e);
            if (reserved) {
                try {
                    ensureDirectory();
                    if (created) Files.deleteIfExists(temporary);
                    usedBytes -= size;
                    fileCount--;
                } catch (IOException | RuntimeException cleanupError) {
                    // 无法回收的临时文件仍占配额；停写，等待显式 cleanup 重新扫描。
                    fail("回收临时文件", cleanupError);
                }
            }
            return Optional.empty();
        }
    }

    @Override
    public synchronized Optional<Slice> read(String sessionId, String id, int offset, int limit) {
        String session = sessionKey(sessionId);
        if (!available || session == null || !validId(id) || offset < 0 || limit <= 0) {
            return Optional.empty();
        }
        Entry entry = entries.get(session + "-" + id + ".tr");
        if (entry == null || offset > entry.totalChars()) return Optional.empty();
        try {
            ensureDirectory();
            if (expired(entry.createdAt(), clock.millis(), ttlMillis)) {
                discard(entry);
                return Optional.empty();
            }
            Slice slice = loadSlice(entry, offset, Math.min(limit, MAX_PAGE_CHARS));
            if (expired(entry.createdAt(), clock.millis(), ttlMillis)) {
                discard(entry);
                return Optional.empty();
            }
            return Optional.of(slice);
        } catch (IOException | RuntimeException e) {
            logFailure("读取", e);
            try {
                discard(entry);
            } catch (IOException | RuntimeException cleanupError) {
                fail("回收失效文件", cleanupError);
            }
            return Optional.empty();
        }
    }

    /** 启动及定时维护：清理过期/损坏/未发布文件，并在降低配额后优先回收最旧条目。 */
    @Override
    public synchronized void cleanup() {
        if (!initialized) return;
        available = false;
        entries.clear();
        usedBytes = 0;
        fileCount = 0;
        try {
            ensureDirectory();
            try (DirectoryStream<Path> files = Files.newDirectoryStream(baseDir)) {
                for (Path path : files) {
                    ensureDirectory();
                    String name = path.getFileName().toString();
                    boolean resultFile = isResultFilename(name);
                    boolean temporary = name.startsWith(TEMP_PREFIX) && name.endsWith(".tmp");
                    // 配错目录时不删除外部文件，也不忽略它们继续写入突破目录配额。
                    if (!resultFile && !temporary) throw new IOException("Non-store entry in dedicated directory");
                    BasicFileAttributes attrs = attributes(path);
                    if (attrs.isSymbolicLink()) {
                        Files.delete(path); // 只删链接本身，绝不跟随。
                        continue;
                    }
                    if (!attrs.isRegularFile()) throw new IOException("Non-regular store entry");
                    if (temporary) {
                        Files.delete(path);
                        continue;
                    }
                    Entry entry;
                    try {
                        entry = readHeader(path);
                        if (expired(entry.createdAt(), clock.millis(), ttlMillis)) {
                            Files.delete(path);
                            continue;
                        }
                        loadSlice(entry, 0, 1); // 固定缓冲校验，包括同长度篡改和无效 UTF-8。
                    } catch (IOException e) {
                        Files.deleteIfExists(path);
                        continue;
                    }
                    entries.put(name, entry);
                    usedBytes += entry.storedBytes();
                    fileCount++;
                    trimToQuota(); // 边扫描边约束索引，避免启动时收集无界的路径列表。
                }
            }
            available = true;
        } catch (IOException | RuntimeException e) {
            fail("清理", e);
        }
    }

    private void purgeExpired() throws IOException {
        long now = clock.millis();
        for (Entry entry : List.copyOf(entries.values())) {
            if (expired(entry.createdAt(), now, ttlMillis)) discard(entry);
        }
    }

    private void trimToQuota() throws IOException {
        while (usedBytes > maxBytes || fileCount > MAX_ENTRIES) {
            Entry oldest = entries.values().stream().min(Comparator.comparingLong(Entry::createdAt)
                    .thenComparing(Entry::filename)).orElseThrow();
            discard(oldest);
        }
    }

    private void discard(Entry entry) throws IOException {
        ensureDirectory();
        Files.deleteIfExists(baseDir.resolve(entry.filename()));
        if (entries.remove(entry.filename()) != null) {
            usedBytes -= entry.storedBytes();
            fileCount--;
        }
    }

    private Entry readHeader(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             DataInputStream input = new DataInputStream(Channels.newInputStream(channel))) {
            return readHeader(input, path.getFileName().toString(), channel.size());
        }
    }

    private Entry readHeader(DataInputStream input, String filename, long fileSize) throws IOException {
        if (input.readInt() != MAGIC) throw new IOException("Invalid store header");
        long createdAt = input.readLong();
        int chars = input.readInt();
        long bytes = input.readLong();
        if (createdAt < 0 || chars < 0 || bytes < chars || bytes > maxEntryBytes
                || fileSize != HEADER_BYTES + bytes) throw new IOException("Invalid store metadata");
        return new Entry(filename, createdAt, chars, (int) bytes);
    }

    private Slice loadSlice(Entry expected, int offset, int limit) throws IOException {
        ensureDirectory();
        Path path = baseDir.resolve(expected.filename());
        if (!attributes(path).isRegularFile()) throw new IOException("Non-regular result file");
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             DataInputStream input = new DataInputStream(Channels.newInputStream(channel))) {
            Entry actual = readHeader(input, expected.filename(), channel.size());
            if (!expected.equals(actual)) throw new IOException("Store metadata changed");
            var digest = sha256();
            try (var reader = new InputStreamReader(new DigestInputStream(input, digest),
                    StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT))) {
                char[] buffer = new char[2048];
                StringBuilder page = new StringBuilder(Math.min(limit, expected.totalChars() - offset));
                long position = 0;
                long end = offset + (long) limit;
                int count;
                while ((count = reader.read(buffer)) != -1) {
                    long next = position + count;
                    if (next > expected.totalChars()) throw new IOException("Store character count mismatch");
                    int from = (int) Math.max(0, Math.min(count, offset - position));
                    int to = (int) Math.max(0, Math.min(count, end - position));
                    if (to > from) page.append(buffer, from, to - from);
                    position = next;
                }
                if (position != expected.totalChars()
                        || !expected.id().equals(HexFormat.of().formatHex(digest.digest()))) {
                    throw new IOException("Store content checksum mismatch");
                }
                return new Slice(page.toString(), offset, expected.totalChars());
            }
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer bytes) throws IOException {
        while (bytes.hasRemaining()) channel.write(bytes);
    }

    private static boolean isResultFilename(String name) {
        return name.length() == 132 && name.charAt(64) == '-' && name.endsWith(".tr")
                && validId(name.substring(0, 64)) && validId(name.substring(65, 129));
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private void ensureDirectory() throws IOException {
        checkDirectories(false);
        if (!Objects.equals(directoryKey, attributes(baseDir).fileKey())) {
            throw new IOException("Store directory identity changed");
        }
    }

    private void checkDirectories(boolean create) throws IOException {
        Path current = baseDir.getRoot();
        for (Path part : baseDir) {
            String name = part.toString();
            if (name.equals(".") || name.equals("..")) throw new IOException("Non-canonical store directory");
            current = current.resolve(part);
            if (create && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(current);
            BasicFileAttributes attrs = attributes(current);
            if (attrs.isSymbolicLink() || !attrs.isDirectory()) throw new IOException("Unsafe store directory");
        }
    }

    private void fail(String operation, Exception error) {
        available = false;
        logFailure(operation, error);
    }

    private static void logFailure(String operation, Exception error) {
        // 异常消息/堆栈可能包含客户端路径或内容，仅记录固定操作和异常类型。
        log.warn("[tool-result-store] {}失败，类型={}", operation, error.getClass().getSimpleName());
    }
}
