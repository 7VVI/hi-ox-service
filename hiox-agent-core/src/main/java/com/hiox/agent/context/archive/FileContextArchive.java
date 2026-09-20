package com.hiox.agent.context.archive;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.hiox.common.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 专用可信目录：所有祖先/会话目录均拒绝 symlink，目录不得被不可信用户替换。
 * 会话哈希隔离；JVM 条带锁 + 文件锁支持同目录多个实例。原文单轮文件永不删除。
 * 原子发布不支持时直接失败（无非原子降级）；force 文件后发布，不承诺所有平台断电目录项持久性。
 */
public final class FileContextArchive implements ContextArchive {
    private static final String TURN = ".turn.json";
    private static final String CHECKPOINT = ".checkpoint.json";
    private static final String INACTIVE = ".inactive";
    private static final Object[] LOCKS = new Object[256];
    static {
        for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object();
    }
    private final Path root;

    public FileContextArchive(Path root) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath();
        try {
            directories(this.root, true);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot initialize context archive", failure);
        }
    }

    @Override
    public void append(String sessionId, Turn turn) {
        Objects.requireNonNull(turn, "turn");
        locked(sessionId, directory -> {
            Path path = file(directory, turn.turnSeq(), TURN);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (!readTurn(path, turn.turnSeq()).equals(turn)) throw new IllegalStateException("Immutable turn conflict");
            } else {
                publish(path, Json.MAPPER.writeValueAsBytes(turn));
            }
            return null;
        });
    }

    @Override
    public List<Turn> read(String sessionId, long afterTurnSeq, int limit) {
        ArchiveSupport.limit(limit);
        return locked(sessionId, directory -> {
            // 只保留当前页的最小 limit 个序号；不收集全历史文件名，也不反序列化页外原文。
            TreeSet<Long> page = new TreeSet<>();
            try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
                for (Path path : files) {
                    Long seq = sequence(path, TURN);
                    if (seq == null || seq <= afterTurnSeq) continue;
                    regular(path);
                    if (inactive(directory, seq)) continue;
                    page.add(seq);
                    if (page.size() > limit) page.pollLast();
                }
            }
            List<Turn> result = new ArrayList<>(page.size());
            for (long seq : page) result.add(readTurn(file(directory, seq, TURN), seq));
            return List.copyOf(result);
        });
    }

    @Override
    public Optional<Checkpoint> latest(String sessionId) {
        return locked(sessionId, directory -> {
            for (long version : recent(directory).descendingSet()) {
                Checkpoint checkpoint = checkpoint(directory, version);
                if (checkpoint != null) return Optional.of(checkpoint);
            }
            return Optional.empty();
        });
    }

    @Override
    public boolean commit(String sessionId, long expectedVersion, Checkpoint next) {
        return locked(sessionId, directory -> {
            TreeSet<Long> versions = recent(directory);
            Checkpoint previous = versions.isEmpty() ? null : checkpoint(directory, versions.last());
            if (!versions.isEmpty() && previous == null) {
                throw new IllegalStateException("Corrupt archive head; repair required");
            }
            if (!ArchiveSupport.advances(expectedVersion, previous, next)) return false;
            Path raw = file(directory, next.coveredThroughTurnSeq(), TURN);
            if (!Files.exists(raw, LinkOption.NOFOLLOW_LINKS)
                    || inactive(directory, next.coveredThroughTurnSeq())) return false;
            readTurn(raw, next.coveredThroughTurnSeq()); // 边界不仅有文件，还必须是可读取的完整原文。
            publish(file(directory, next.version(), CHECKPOINT), Json.MAPPER.writeValueAsBytes(next));
            trim(directory);
            return true;
        });
    }

    @Override
    public void supersede(String sessionId, long turnSeq) {
        locked(sessionId, directory -> {
            if (turnSeq < 0) return null;
            Path raw = file(directory, turnSeq, TURN);
            if (!Files.exists(raw, LinkOption.NOFOLLOW_LINKS)) return null;
            readTurn(raw, turnSeq);
            if (!inactive(directory, turnSeq)) publish(file(directory, turnSeq, INACTIVE), new byte[0]);
            return null;
        });
    }

    private Turn readTurn(Path path, long sequence) throws IOException {
        Turn turn = load(path, Turn.class);
        if (turn == null || turn.turnSeq() != sequence) throw new IOException("Corrupt archived turn");
        return turn;
    }

    private Checkpoint checkpoint(Path directory, long version) throws IOException {
        try {
            Checkpoint checkpoint = load(file(directory, version, CHECKPOINT), Checkpoint.class);
            return checkpoint != null && checkpoint.version() == version && checkpoint.valid() ? checkpoint : null;
        } catch (JsonProcessingException invalidJson) {
            return null; // 数据损坏可回退，文件权限/设备/目录故障则向上抛出。
        }
    }

    private static <T> T load(Path path, Class<T> type) throws IOException {
        directories(path.getParent(), false);
        regular(path);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            return Json.MAPPER.readerFor(type)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(Channels.newInputStream(channel));
        }
    }

    private static boolean inactive(Path directory, long seq) throws IOException {
        Path marker = file(directory, seq, INACTIVE);
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return false;
        regular(marker);
        return true;
    }

    private static TreeSet<Long> recent(Path directory) throws IOException {
        TreeSet<Long> versions = new TreeSet<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path path : files) {
                Long version = sequence(path, CHECKPOINT);
                if (version == null) continue;
                regular(path);
                versions.add(version);
                if (versions.size() > 3) versions.pollFirst();
            }
        }
        return versions;
    }

    private static void trim(Path directory) throws IOException {
        TreeSet<Long> keep = recent(directory);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path path : files) {
                Long version = sequence(path, CHECKPOINT);
                if (version != null && !keep.contains(version)) {
                    regular(path);
                    Files.delete(path); // 仅清理本格式 checkpoint；原文/marker/其他文件不动。
                }
            }
        }
    }

    private static Path file(Path directory, long seq, String suffix) {
        return directory.resolve(String.format(Locale.ROOT, "%020d", seq) + suffix);
    }

    private static Long sequence(Path path, String suffix) {
        String name = path.getFileName().toString();
        if (name.length() != 20 + suffix.length() || !name.endsWith(suffix)) return null;
        for (int i = 0; i < 20; i++) if (name.charAt(i) < '0' || name.charAt(i) > '9') return null;
        try {
            return Long.parseLong(name.substring(0, 20));
        } catch (NumberFormatException outsideLongRange) {
            return null;
        }
    }

    private static void publish(Path target, byte[] bytes) throws IOException {
        directories(target.getParent(), false);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Archive target already exists");
        Path temporary = target.resolveSibling(".context-archive-" + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            directories(target.getParent(), false);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            directories(target.getParent(), false);
            Files.deleteIfExists(temporary);
        }
    }

    private <T> T locked(String sessionId, Operation<T> operation) {
        String session = ArchiveSupport.session(sessionId);
        String key = HexFormat.of().formatHex(ArchiveSupport.sha256().digest(session.getBytes(StandardCharsets.UTF_8)));
        Path directory = root.resolve(key);
        Object mutex = LOCKS[Math.floorMod(directory.toString().toLowerCase(Locale.ROOT).hashCode(), LOCKS.length)];
        synchronized (mutex) {
            try {
                directories(directory, true);
                Path lock = directory.resolve(".archive.lock");
                if (Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) regular(lock);
                try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                     var ignored = channel.lock()) {
                    directories(directory, false);
                    return operation.run(directory);
                }
            } catch (IOException failure) {
                throw new UncheckedIOException("Context archive storage failure", failure);
            }
        }
    }

    private static void regular(Path path) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()) {
            throw new IOException("Unsafe archive file");
        }
    }

    private static void directories(Path path, boolean create) throws IOException {
        Path current = path.getRoot();
        for (Path part : path) {
            if (part.toString().equals(".") || part.toString().equals("..")) throw new IOException("Non-canonical archive root");
            current = current.resolve(part);
            if (create && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.createDirectory(current);
                } catch (java.nio.file.FileAlreadyExistsException concurrentCreation) {
                    // 独立实例可能同时建目录，仍需下面的 NOFOLLOW 类型校验。
                }
            }
            if (!Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()) {
                throw new IOException("Unsafe archive directory");
            }
        }
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run(Path directory) throws IOException;
    }
}
