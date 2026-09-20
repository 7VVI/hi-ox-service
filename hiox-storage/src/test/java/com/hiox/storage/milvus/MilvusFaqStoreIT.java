package com.hiox.storage.milvus;

import com.hiox.model.embed.EmbeddingClient;
import com.hiox.storage.vector.VectorFaqStore;
import com.hiox.rag.faq.FaqEntry;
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
 * 真实 Milvus 连通性冒烟（建集合/分区/索引 → 灌入 → 检索 → 清理）。
 * 默认禁用；设 MILVUS_IT=true 且 MILVUS_HOST/MILVUS_PORT 有效后手动运行：
 * <pre>MILVUS_IT=true mvn -pl hiox-storage test -Dtest=MilvusFaqStoreIT</pre>
 * 使用独立集合 faq_knowledge_it（dim=8 假向量），结束自动删除，不污染正式库。
 */
@TestMethodOrder(OrderAnnotation.class)
@EnabledIfEnvironmentVariable(named = "MILVUS_IT", matches = "true")
class MilvusFaqStoreIT {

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
    static final String COLL = "faq_knowledge_it_" + System.currentTimeMillis() % 100000;

    static MilvusFaqStore smokeStore() {
        return new MilvusFaqStore(HOST, PORT, "", "", 1024, fakeEmbedding(), COLL);
    }

    static FaqEntry entry(String q, String line) {
        FaqEntry e = new FaqEntry(q, "答案-" + q, line, "测试大类");
        e.setSource("it-smoke");
        return e;
    }

    @Test
    @Order(1)
    void cleanupAndEnsure_createsAndLoads() {
        var store = smokeStore();
        store.dropIfExists();      // 上轮残留（可能维度不同）先清掉，保证本轮确定性
        store.ensureCollection();
        String desc = store.describe();
        System.out.println("[it] schema: " + desc);
        assertTrue(desc.contains("embedding"), "集合应存在: " + desc);
    }

    @Test
    @Order(2)
    void ingest_thenSearch_hitsIngestedQuestion() throws Exception {
        var store = smokeStore();
        int n = store.ingest("it-smoke", List.of(
                entry("注册码过期了怎么办", "RTK"),
                entry("推进器有打铁声怎么办", "MARINE")));
        assertEquals(2, n);

        // 数据可见性可能有延迟（后台自动 flush）：轮询检索最多 3 次
        List<VectorFaqStore.FaqHit> hits = List.of();
        for (int attempt = 1; attempt <= 3; attempt++) {
            hits = store.search("注册码过期了怎么处理", 2, 5000);
            if (!hits.isEmpty()) {
                break;
            }
            long cnt = store.count();
            System.out.println("[it] attempt " + attempt + ": hits=0, count=" + cnt
                    + "（count>0 说明数据已入但检索不可见）");
            Thread.sleep(2000);
        }
        assertTrue(hits.size() >= 1, "应至少命中 1 条");
        assertTrue(hits.get(0).question().contains("注册码"));
        assertTrue(hits.get(0).score() > 0f);
    }

    @Test
    @Order(3)
    void drop_smokeCollection() {
        smokeStore().drop();
    }

    private static void assertEquals(Object expected, Object actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }
}