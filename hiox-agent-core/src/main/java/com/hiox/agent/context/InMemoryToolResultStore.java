package com.hiox.agent.context;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** 字节配额包含每条 24 字节头部开销；TTL 从首次写入起算，重复写入和读取均不续期。 */
public final class InMemoryToolResultStore implements ToolResultStore {
    // 两种适配器共享相同的编码、配额及分页语义，不扩展公共端口。
    static final int HEADER_BYTES = 24;
    static final int MAX_ENTRIES = 10_000;
    static final int MAX_PAGE_CHARS = 4096;

    private final long ttlMillis;
    private final long maxBytes;
    private final int maxEntryBytes;
    private final Clock clock;
    private final Map<String, Entry> entries = new HashMap<>();
    private long usedBytes;

    private record Entry(byte[] bytes, int totalChars, long createdAt) {
        long storedBytes() { return HEADER_BYTES + (long) bytes.length; }
    }

    public InMemoryToolResultStore(Duration ttl, long maxBytes, int maxEntryBytes) {
        this(ttl, maxBytes, maxEntryBytes, Clock.systemUTC());
    }

    // 注入时间仅供同包确定性测试使用。
    InMemoryToolResultStore(Duration ttl, long maxBytes, int maxEntryBytes, Clock clock) {
        this.ttlMillis = validateLimits(ttl, maxBytes, maxEntryBytes);
        this.maxBytes = maxBytes;
        this.maxEntryBytes = maxEntryBytes;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public synchronized Optional<Reference> put(String sessionId, String content) {
        String session = sessionKey(sessionId);
        if (session == null || maxBytes < HEADER_BYTES) return Optional.empty();
        byte[] bytes = encode(content, (int) Math.min(maxEntryBytes, maxBytes - HEADER_BYTES));
        if (bytes == null) return Optional.empty();
        cleanup();
        String id = digest(bytes);
        String key = session + "-" + id;
        Entry existing = entries.get(key);
        if (existing != null) return Optional.of(new Reference(id, existing.totalChars()));
        long size = HEADER_BYTES + (long) bytes.length;
        if (entries.size() >= MAX_ENTRIES || size > maxBytes - usedBytes) return Optional.empty();
        entries.put(key, new Entry(bytes, content.length(), clock.millis()));
        usedBytes += size;
        return Optional.of(new Reference(id, content.length()));
    }

    @Override
    public synchronized Optional<Slice> read(String sessionId, String id, int offset, int limit) {
        String session = sessionKey(sessionId);
        if (session == null || !validId(id) || offset < 0 || limit <= 0) return Optional.empty();
        String key = session + "-" + id;
        Entry entry = entries.get(key);
        if (entry == null) return Optional.empty();
        if (expired(entry.createdAt(), clock.millis(), ttlMillis)) {
            entries.remove(key);
            usedBytes -= entry.storedBytes();
            return Optional.empty();
        }
        if (offset > entry.totalChars()) return Optional.empty();
        String content = new String(entry.bytes(), StandardCharsets.UTF_8);
        int length = Math.min(Math.min(limit, MAX_PAGE_CHARS), entry.totalChars() - offset);
        return Optional.of(new Slice(content.substring(offset, offset + length), offset, entry.totalChars()));
    }

    @Override
    public synchronized void cleanup() {
        long now = clock.millis();
        var iterator = entries.values().iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next();
            if (expired(entry.createdAt(), now, ttlMillis)) {
                iterator.remove();
                usedBytes -= entry.storedBytes();
            }
        }
    }

    static long validateLimits(Duration ttl, long maxBytes, int maxEntryBytes) {
        Objects.requireNonNull(ttl, "ttl");
        long millis;
        try {
            millis = ttl.toMillis();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("ttl is too large", e);
        }
        if (millis <= 0 || maxBytes <= 0 || maxEntryBytes <= 0) {
            throw new IllegalArgumentException("ttl must be at least 1ms; byte limits must be positive");
        }
        return millis;
    }

    static boolean expired(long createdAt, long now, long ttlMillis) {
        return now < createdAt || now - createdAt >= ttlMillis;
    }

    static boolean validId(String id) {
        if (id == null || id.length() != 64) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    static String sessionKey(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        // 会话标识仅参与哈希；绝不将客户端字符串拼成目录，也不保留无界的标识字符串。
        byte[] bytes = encode(sessionId, 4096);
        return bytes == null ? null : digest(bytes);
    }

    /** 先计算大小再分配，拒绝畸形 UTF-16，避免 UTF-8 替换字符造成内容地址碰撞。 */
    static byte[] encode(String content, int limit) {
        if (content == null || content.length() > limit) return null;
        long size = 0;
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= content.length() || !Character.isLowSurrogate(content.charAt(i))) return null;
                size += 4;
            } else if (Character.isLowSurrogate(c)) {
                return null;
            } else {
                size += c < 0x80 ? 1 : c < 0x800 ? 2 : 3;
            }
            if (size > limit) return null;
        }
        return content.getBytes(StandardCharsets.UTF_8);
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(sha256().digest(bytes));
    }
}
