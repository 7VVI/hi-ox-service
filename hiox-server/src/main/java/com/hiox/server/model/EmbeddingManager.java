package com.hiox.server.model;

import com.hiox.model.embed.EmbeddingClient;
import com.hiox.model.embed.OpenAiCompatEmbeddingClient;
import com.hiox.storage.mysql.entity.ModelConfigEntity;
import com.hiox.storage.mysql.mapper.ModelConfigMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 向量模型管理器：按模型名从「模型管理」配置中构建 OpenAI 兼容向量客户端，
 * 供知识库按库选择向量模型（摄取与检索双端路由）。未配置/查不到时回退默认客户端。
 */
public final class EmbeddingManager {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingManager.class);

    private final EmbeddingClient defaultClient;
    private final ModelConfigMapper modelConfigs;
    private final ConcurrentHashMap<String, EmbeddingClient> cache = new ConcurrentHashMap<>();

    public EmbeddingManager(EmbeddingClient defaultClient, ModelConfigMapper modelConfigs) {
        this.defaultClient = defaultClient;
        this.modelConfigs = modelConfigs;
    }

    /** 按模型名取向量客户端；空名/未配置/不可用 → 默认客户端。 */
    public EmbeddingClient forName(String embedModel) {
        if (embedModel == null || embedModel.isBlank()) {
            return defaultClient;
        }
        return cache.computeIfAbsent(embedModel.trim(), this::build);
    }

    /** 模型配置变更后调用：清空全部缓存（下次按新配置重建，避免旧客户端被复用）。 */
    public void clearCache() {
        cache.clear();
        log.info("[embed-mgr] 向量模型缓存已清空（配置变更）");
    }

    /** 仅驱逐指定模型（保留其它模型已建立的连接）。 */
    public void evict(String name) {
        if (name != null) {
            cache.remove(name.trim());
        }
    }

    private EmbeddingClient build(String name) {
        ModelConfigEntity row = modelConfigs.selectByTypeName("EMBED", name);
        if (row == null || !Boolean.TRUE.equals(row.getEnabled())) {
            log.warn("[embed-mgr] 向量模型「{}」未配置或已停用，回退默认向量模型", name);
            return defaultClient;
        }
        String key = resolveKey(row);
        if (row.getBaseUrl() == null || row.getBaseUrl().isBlank() || key == null) {
            log.warn("[embed-mgr] 向量模型「{}」缺少 base-url 或 api-key，回退默认向量模型", name);
            return defaultClient;
        }
        var client = new OpenAiCompatEmbeddingClient(row.getBaseUrl(), key, name);
        log.info("[embed-mgr] 向量模型「{}」就绪（base={}, dims={}）", name, row.getBaseUrl(), row.getDims());
        return client;
    }

    /** api_key_env 优先；显式 key（非掩码）兜底。 */
    private String resolveKey(ModelConfigEntity row) {
        if (row.getApiKeyEnv() != null && !row.getApiKeyEnv().isBlank()) {
            String env = System.getenv(row.getApiKeyEnv().trim());
            if (env != null && !env.isBlank()) {
                return env.trim();
            }
        }
        String key = row.getApiKey();
        return key != null && !key.isBlank() && !key.contains("****") ? key : null;
    }
}