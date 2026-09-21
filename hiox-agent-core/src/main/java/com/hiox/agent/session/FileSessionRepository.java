package com.hiox.agent.session;

import com.hiox.common.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * 文件版会话仓储：与 {@link SessionRepository.InMemory} 同吞吐的内存读写，
 * 每个会话一份 JSON 快照落盘（{@code sessions-dir}/{id}.json），
 * 启动时全部装载、启动后增量落盘 —— 服务重启不丢会话，会话可跨进程存活。
 *
 * 快照为全量覆盖写（写临时文件 + 原子改名，避免崩溃产生半截文件）；
 * 单实例部署形态与 FileRolloutStore 对齐；多副本生产切换 MySqlSessionRepository。
 */
public final class FileSessionRepository implements SessionRepository {

    private static final Logger log = LoggerFactory.getLogger(FileSessionRepository.class);

    private final Path baseDir;
    private final Map<String, SessionState> store = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Set<String> busySessions = ConcurrentHashMap.newKeySet();
    private final Object writeLock = new Object();

    public FileSessionRepository(Path baseDir) {
        this.baseDir = baseDir;
        try {
            Files.createDirectories(baseDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建会话目录: " + baseDir, e);
        }
        loadAll();
    }

    /** 启动装载：既有快照全部恢复进内存；损坏快照跳过不阻塞启动。 */
    private void loadAll() {
        int loaded = 0;
        try (Stream<Path> files = Files.list(baseDir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                try {
                    var snap = Json.MAPPER.readValue(f.toFile(), SessionSnapshot.class);
                    store.put(snap.id(), snap.restore());
                    loaded++;
                } catch (Exception parseFail) {
                    log.warn("[session] 快照解析失败，跳过: {} ({})", f.getFileName(), parseFail.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("[session] 扫描会话快照目录失败: {}", e.getMessage());
        }
        log.info("[session] 会话快照恢复 {} 个：{}", loaded, baseDir);
    }

    @Override
    public SessionState create(String userId, String channel) {
        var s = new SessionState(com.hiox.common.Ids.id("conv"), userId, channel);
        store.put(s.id(), s);
        persist(s);
        return s;
    }

    @Override
    public Optional<SessionState> find(String sessionId) {
        SessionState cached = store.get(sessionId);
        if (cached != null) {
            return Optional.of(cached);
        }
        // 懒加载兜底：启动后由其它副本写入的快照（单机重启场景主要靠启动装载命中）
        return loadFromDisk(sessionId);
    }

    private Optional<SessionState> loadFromDisk(String sessionId) {
        Path f = fileOf(sessionId);
        if (!Files.exists(f)) {
            return Optional.empty();
        }
        try {
            var snap = Json.MAPPER.readValue(f.toFile(), SessionSnapshot.class);
            store.put(sessionId, snap.restore());
            return Optional.of(store.get(sessionId));
        } catch (Exception e) {
            log.warn("[session] 快照加载失败 {}: {}", sessionId, e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void save(SessionState state) {
        store.put(state.id(), state);
        persist(state);
    }

    @Override
    public boolean tryLockTurn(String sessionId) {
        var lock = lockOf(sessionId);
        lock.lock();
        try {
            if (busySessions.contains(sessionId)) {
                return false;
            }
            busySessions.add(sessionId);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void unlockTurn(String sessionId) {
        var lock = lockOf(sessionId);
        lock.lock();
        try {
            busySessions.remove(sessionId);
        } finally {
            lock.unlock();
        }
    }

    // ----------------------------------------------------------- 快照落盘

    private Path fileOf(String sessionId) {
        return baseDir.resolve(sanitize(sessionId) + ".json");
    }

    private static String sanitize(String sessionId) {
        return sessionId.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    /** 全量覆盖写：临时文件 + 原子改名，避免崩溃/并发读看到半截快照。 */
    private void persist(SessionState state) {
        Path target = fileOf(state.id());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        synchronized (writeLock) {
            try {
                Files.writeString(tmp, Json.toJson(SessionSnapshot.of(state)), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                log.warn("[session] 会话 {} 快照写盘失败: {}", state.id(), e.getMessage());
            }
        }
    }

    private ReentrantLock lockOf(String sessionId) {
        return locks.computeIfAbsent(sessionId, k -> new ReentrantLock());
    }

    /**
     * 会话快照 = <b>仅元数据</b>（Jackon 原生支持 record）。
     *
     * <p>{@code rollingSummary} 与 {@code history} 只用于读取旧版本文件做单向迁移：
     * 新写入一律为 null，原始对话与摘要的事实源是 {@code ContextArchive}。</p>
     */
    record SessionSnapshot(String id, String userId, String channel, String rollingSummary,
                           Map<String, String> slots, ClarifyPending pendingClarify,
                           List<TurnSnapshot> history, String title, String skillListing) {

        static SessionSnapshot of(SessionState s) {
            return new SessionSnapshot(s.id(), s.userId(), s.channel(), null,
                    s.slots().snapshot(), s.pendingClarify(), null, s.title(), s.skillListing());
        }

        SessionState restore() {
            var s = new SessionState(id, userId, channel);
            // 旧快照可能带原文/摘要：载入内存后由 ConversationMemory 单向迁移进归档，不再回写。
            s.setRollingSummary(rollingSummary == null ? "" : rollingSummary);
            s.slots().loadFrom(slots == null ? Map.of() : slots);
            s.setPendingClarify(pendingClarify);
            if (history != null) {
                history.forEach(t -> s.history().addLast(t));
            }
            s.setTitle(title);
            s.setSkillListing(skillListing);
            return s;
        }
    }
}