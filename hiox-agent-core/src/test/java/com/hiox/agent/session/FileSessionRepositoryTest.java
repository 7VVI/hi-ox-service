package com.hiox.agent.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 文件快照仓储：跨实例（等价于服务重启）恢复会话的往返测试。 */
class FileSessionRepositoryTest {

    @TempDir
    Path dir;

    @Test
    void persistsAndRestoresMetadataOnlyAcrossInstances() {
        FileSessionRepository first = new FileSessionRepository(dir);
        var s = first.create("u1", "web");
        s.setRollingSummary("sum-v1");
        s.slots().put(SlotMemory.LAST_PRODUCT_SKU, "SKU-9");
        s.addTurn("你好", "你好！有什么可以帮您？", 5);
        first.save(s);

        // 新实例 = 模拟服务重启：内存全空，只能靠快照恢复
        FileSessionRepository second = new FileSessionRepository(dir);
        var restored = second.find(s.id()).orElseThrow();
        assertEquals("u1", restored.userId());
        assertEquals("web", restored.channel());
        assertEquals("SKU-9", restored.slots().get(SlotMemory.LAST_PRODUCT_SKU).orElse(null));
        // 不变量：快照只承载元数据；原文与摘要是 append-only 归档的事实源，不随会话快照落盘。
        assertTrue(restored.history().isEmpty(), "会话快照不得承载原文投影");
        assertTrue(restored.rollingSummary().isBlank(), "摘要只存在于归档检查点");
    }

    @Test
    void saveOverwritesSnapshot() {
        FileSessionRepository repo = new FileSessionRepository(dir);
        var s = repo.create("u2", "web");
        s.slots().put(SlotMemory.LAST_PRODUCT_SKU, "A");
        repo.save(s);

        s.slots().put(SlotMemory.LAST_PRODUCT_SKU, "B");
        repo.save(s);

        var restored = new FileSessionRepository(dir).find(s.id()).orElseThrow();
        assertEquals("B", restored.slots().get(SlotMemory.LAST_PRODUCT_SKU).orElse(null));
    }

    @Test
    void unknownIdReturnsEmpty() {
        assertTrue(new FileSessionRepository(dir).find("conv_nope").isEmpty());
    }

    @Test
    void turnLockPreventsConcurrentTurn() {
        FileSessionRepository repo = new FileSessionRepository(dir);
        var s = repo.create("u3", "web");
        assertTrue(repo.tryLockTurn(s.id()));
        assertFalse(repo.tryLockTurn(s.id()));
        repo.unlockTurn(s.id());
        assertTrue(repo.tryLockTurn(s.id()));
    }
}