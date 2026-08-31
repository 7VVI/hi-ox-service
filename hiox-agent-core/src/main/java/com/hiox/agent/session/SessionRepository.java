package com.hiox.agent.session;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** 会话仓储 SPI。P0 内存实现；生产切换 PostgreSQL/Redis 实现后接口不变。 */
public interface SessionRepository {

    SessionState create(String userId, String channel);

    Optional<SessionState> find(String sessionId);

    void save(SessionState state);

    /** 同一会话回合互斥（快速失败语义）；返回 true 表示获取成功。 */
    boolean tryLockTurn(String sessionId);

    void unlockTurn(String sessionId);

    /** 内存实现（开发/测试/单机部署可用；多副本需换 Redis 分布式实现）。 */
    final class InMemory implements SessionRepository {

        private final Map<String, SessionState> store = new ConcurrentHashMap<>();
        private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
        private final Set<String> busySessions = ConcurrentHashMap.newKeySet();

        @Override
        public SessionState create(String userId, String channel) {
            var s = new SessionState(com.hiox.common.Ids.id("conv"), userId, channel);
            store.put(s.id(), s);
            return s;
        }

        @Override
        public Optional<SessionState> find(String sessionId) {
            return Optional.ofNullable(store.get(sessionId));
        }

        @Override
        public void save(SessionState state) {
            // 引用型存储无需动作；序列化实现在此持久化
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

        private ReentrantLock lockOf(String sessionId) {
            return locks.computeIfAbsent(sessionId, k -> new ReentrantLock());
        }
    }
}
