package com.hiox.storage.milvus;

import com.hiox.model.embed.EmbeddingClient;
import com.hiox.storage.vector.VectorKbChunkStore;
import com.hiox.rag.Chunk;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;

import static org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Milvus KB 分块镜像冒烟（建集合/索引 → 镜像 → 检索 → 清理）。
 * 默认禁用；设 MILVUS_IT=true 且 MILVUS_HOST/MILVUS_PORT 有效后手动运行：
 * <pre>MILVUS_IT=true mvn -pl hiox-storage test -Dtest=MilvusKbChunkStoreIT</pre>
 * 使用独立集合 kb_knowledge_it（dim=1024 假向量），结束自动删除，不污染正式库。
 */
@TestMethodOrder(OrderAnnotation.class)
@EnabledIfEnvironmentVariable(named = "MILVUS_IT", matches = "true")
class MilvusKbChunkStoreIT {

    static final String HOST = env("MILVUS_HOST", "172.16.36.45");
    static final int PORT = Integer.parseInt(env("MILVUS_PORT", "19530"));

    /** 确定性假向量（1024 维：该共享 Milvus 强制所有向量 1024 维），支撑检索断言。 */
    static EmbeddingClient fakeEmbedding() {
        return new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                float[] v = new float[1024];
                for (int i = 0; i < text.length(); i++) {
                    v[i % 1024] += (text.charAt(i) % 7) / 7f;
                }
                return v;
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                return texts.stream().map(this::embed).toList();
            }
        };
    }

    static String env(String key, String def) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? def : v;
    }

    /** 随机后缀：规避共享 Milvus 上同名集合的陈旧元数据（drop→重建竞态）。 */
    static final String COLL = "kb_knowledge_it_" + System.currentTimeMillis() % 100000;

    static MilvusKbChunkStore smokeStore() {
        return new MilvusKbChunkStore(HOST, PORT, "", "", 1024, fakeEmbedding(), COLL);
    }

    @Test
    @Order(1)
    void cleanupAndEnsure_createsAndLoads() {
        var store = smokeStore();
        store.dropIfExists();      // 上轮残留（可能维度不同）先清掉，保证本轮确定性
        store.ensureCollection();
        assertEquals(0, store.count(), "新集合应为空");
    }

    @Test
    @Order(2)
    void mirror_thenSearch_hitsIngestedChunk() throws Exception {
        var store = smokeStore();
        store.replaceDocument("D55", List.of(
                new Chunk("D55", "HT-2000 操作手册", 1, "电池与续航：标配 5200mAh 智能电池，正常作业续航约 45 分钟。"),
                new Chunk("D55", "HT-2000 操作手册", 2, "安装步骤：先安装机臂并锁紧，再接入云台与镜头，最后校准指南针。")));

        // 数据可见性可能有延迟（后台自动 flush）：轮询检索最多 3 次
        List<VectorKbChunkStore.KbHit> hits = List.of();
        for (int attempt = 1; attempt <= 3; attempt++) {
            hits = store.search("HT-2000 电池续航多久", 2, 5000);
            if (!hits.isEmpty()) {
                break;
            }
            System.out.println("[it] attempt " + attempt + ": hits=0, count=" + store.count());
            Thread.sleep(2000);
        }
        assertTrue(hits.size() >= 1, "应至少命中 1 条");
        assertEquals("D55", hits.get(0).docId());
        assertTrue(hits.get(0).score() > 0f);
    }

    @Test
    @Order(3)
    void removeByDoc_clearsMirror() {
        var store = smokeStore();
        store.remove("D55");
        assertEquals(0, store.count(), "按文档删除后集合应为空");
    }

    @Test
    @Order(4)
    void drop_smokeCollection() {
        smokeStore().drop();
    }
}
