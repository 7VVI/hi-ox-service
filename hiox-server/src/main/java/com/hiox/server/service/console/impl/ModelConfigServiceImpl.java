package com.hiox.server.service.console.impl;

import com.hiox.common.Ids;
import com.hiox.common.Json;
import com.hiox.common.util.Digests;
import com.hiox.model.embed.EmbeddingClient;
import com.hiox.model.embed.OpenAiCompatEmbeddingClient;
import com.hiox.model.factory.OpenAiProviderProps;
import com.hiox.model.factory.ProviderFactory;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.storage.mysql.vo.ModelConfigSaveReqVO;
import com.hiox.storage.mysql.vo.ModelConfigVO;
import com.hiox.storage.mysql.vo.ModelReloadVO;
import com.hiox.server.model.FakeStreamingChatClient;
import com.hiox.server.model.ReloadableChatModelClient;
import com.hiox.server.api.common.ConsoleException;
import com.hiox.server.model.ReloadableEmbeddingClient;
import com.hiox.server.service.console.ModelConfigService;
import com.hiox.storage.mysql.entity.ModelConfigEntity;
import com.hiox.storage.mysql.mapper.ModelConfigMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 模型管理服务实现：DB 配置为事实源（启用状态），保存/删除/启停后热重建并原子替换客户端。
 * DB 无启用配置时回退 yml providers，仍无则 fake 演示模型（fakeEnabled 才允许）。
 */
@Service
public class ModelConfigServiceImpl implements ModelConfigService {

    private static final Logger log = LoggerFactory.getLogger(ModelConfigServiceImpl.class);
    private static final String TYPE_CHAT = "CHAT";
    private static final String TYPE_EMBED = "EMBED";

    private final ModelConfigMapper mapper;
    private final ReloadableChatModelClient reloadableChat;
    private final ReloadableEmbeddingClient reloadableEmbedding;
    private final com.hiox.server.config.HarnessConfig.ModelChainSettings chainSettings;
    private final com.hiox.server.config.HarnessConfig.EmbedSettings embedSettings;
    private final boolean fakeEnabled;

    public ModelConfigServiceImpl(ModelConfigMapper mapper,
                                  ReloadableChatModelClient reloadableChat,
                                  ReloadableEmbeddingClient reloadableEmbedding,
                                  com.hiox.server.config.HarnessConfig.ModelChainSettings chainSettings,
                                  com.hiox.server.config.HarnessConfig.EmbedSettings embedSettings,
                                  @Value("${hiox.dev.fake-model:true}") boolean fakeEnabled) {
        this.mapper = mapper;
        this.reloadableChat = reloadableChat;
        this.reloadableEmbedding = reloadableEmbedding;
        this.chainSettings = chainSettings;
        this.embedSettings = embedSettings;
        this.fakeEnabled = fakeEnabled;
    }

    /** 启动即把 DB 启用配置热替换进客户端（DB 优先；DB 异常/无配置保持 yml 初始态）。 */
    @jakarta.annotation.PostConstruct
    void reloadFromDatabaseOnStartup() {
        try {
            reloadChat();
            reloadEmbedding();
        } catch (Exception e) {
            log.warn("[model] 启动时 DB 配置加载失败，保持 yml 初始链: {}", e.toString());
        }
    }

    // ------------------------------------------------------------- 查询

    @Override
    public List<ModelConfigVO> listChat() {
        return toVos(mapper.selectByType(TYPE_CHAT));
    }

    @Override
    public List<ModelConfigVO> listEmbed() {
        return toVos(mapper.selectByType(TYPE_EMBED));
    }

    // ------------------------------------------------------------- 保存 / 删除 / 启停

    @Override
    public ModelReloadVO saveChat(ModelConfigSaveReqVO req) {
        validate(req, false);
        persist(req, TYPE_CHAT);
        return reloadChat();
    }

    @Override
    public ModelReloadVO saveEmbed(ModelConfigSaveReqVO req) {
        validate(req, true);
        persist(req, TYPE_EMBED);
        return reloadEmbedding();
    }

    @Override
    public ModelReloadVO delete(String id) {
        ModelConfigEntity cfg = mapper.selectById(id);
        if (cfg == null) {
            return new ModelReloadVO(false, "配置不存在");
        }
        mapper.delete(id);
        return switch (cfg.getConfigType()) {
            case TYPE_EMBED -> reloadEmbedding();
            default -> reloadChat();
        };
    }

    @Override
    public ModelReloadVO setEnabled(String id, boolean enabled) {
        ModelConfigEntity cfg = mapper.selectById(id);
        if (cfg == null) {
            return new ModelReloadVO(false, "配置不存在");
        }
        mapper.updateEnabled(id, enabled);
        return switch (cfg.getConfigType()) {
            case TYPE_EMBED -> reloadEmbedding();
            default -> reloadChat();
        };
    }

    // ------------------------------------------------------------- 热重载

    /** 从 DB 启用配置重建兜底链并原子替换；DB 无配置回退 yml；失败保持旧链不替换。 */
    private synchronized ModelReloadVO reloadChat() {
        List<ModelConfigEntity> enabled = mapper.selectByType(TYPE_CHAT).stream()
                .filter(c -> c.getEnabled() != null && c.getEnabled()).toList();
        try {
            ChatModelClient next = buildChatClient(enabled);
            reloadableChat.swap(next);
            log.info("[model] 兜底链已热更新: {}",
                    enabled.stream().map(c -> c.getPriority() + ":" + c.getName()).toList());
            return new ModelReloadVO(true, "兜底链已热更新（" + enabled.size() + " 个模型）");
        } catch (Exception e) {
            log.warn("[model] 兜底链热更新失败，保持旧链: {}", e.toString());
            return new ModelReloadVO(false, "热更新失败，已保持旧链：" + e.getMessage());
        }
    }

    private ChatModelClient buildChatClient(List<ModelConfigEntity> enabled) {
        if (!enabled.isEmpty()) {
            List<OpenAiProviderProps> props = enabled.stream()
                    .map(ModelConfigServiceImpl::toProps)
                    .toList();
            return ProviderFactory.buildChain(props, System::getenv);
        }
        // DB 无启用配置 → yml 回退
        var usable = chainSettings.getProviders().stream()
                .filter(p -> {
                    String k = p.resolvedApiKey(System::getenv);
                    return k != null && !k.isBlank();
                })
                .toList();
        if (!usable.isEmpty()) {
            return ProviderFactory.buildChain(usable, System::getenv);
        }
        if (!chainSettings.getProviders().isEmpty()) {
            log.warn("[model] yml 已声明 {} 个供应商但均缺少 API Key", chainSettings.getProviders().size());
        }
        if (fakeEnabled) {
            return new FakeStreamingChatClient();
        }
        throw new IllegalStateException("没有任何可用模型配置（DB 与 yml 均为空）");
    }

    /** 取启用的 EMBED 配置（优先级最小者）重建向量客户端并原子替换；无启用配置回退 yml（未配置则为 null）。 */
    private synchronized ModelReloadVO reloadEmbedding() {
        List<ModelConfigEntity> enabled = mapper.selectByType(TYPE_EMBED).stream()
                .filter(c -> c.getEnabled() != null && c.getEnabled()).toList();
        if (enabled.isEmpty()) {
            EmbeddingClient fallback = embedSettings.configured()
                    ? new OpenAiCompatEmbeddingClient(embedSettings.getBaseUrl(),
                            embedSettings.getApiKeyEnv() == null ? ""
                                    : java.util.Objects.requireNonNullElse(
                                            System.getenv(embedSettings.getApiKeyEnv()), ""),
                            embedSettings.getModel())
                    : null;
            reloadableEmbedding.swap(fallback);
            log.info("[model] 向量模型回退 yml 配置（{}）", fallback != null ? "已配置" : "未配置");
            return new ModelReloadVO(true, "向量模型已回退 yml 配置");
        }
        try {
            ModelConfigEntity cfg = enabled.stream()
                    .min(Comparator.comparingInt(c ->
                            c.getPriority() == null ? Integer.MAX_VALUE : c.getPriority()))
                    .orElseThrow();
            var client = new OpenAiCompatEmbeddingClient(nz(cfg.getBaseUrl()),
                    resolveKey(cfg), nz(cfg.getName()));
            reloadableEmbedding.swap(client);
            log.info("[model] 向量模型已热更新: {} dims={}", cfg.getName(), cfg.getDims());
            return new ModelReloadVO(true, "向量模型已热更新（" + cfg.getName() + "）");
        } catch (Exception e) {
            log.warn("[model] 向量模型热更新失败，保持旧客户端: {}", e.toString());
            return new ModelReloadVO(false, "热更新失败，已保持旧客户端：" + e.getMessage());
        }
    }

    private static String resolveKey(ModelConfigEntity cfg) {
        if (cfg.getApiKey() != null && !cfg.getApiKey().isBlank()) {
            return cfg.getApiKey();
        }
        String env = cfg.getApiKeyEnv();
        return env == null || env.isBlank() ? "" :
                java.util.Objects.requireNonNullElse(System.getenv(env), "");
    }

    private static OpenAiProviderProps toProps(ModelConfigEntity c) {
        var p = new OpenAiProviderProps();
        p.setName(c.getName());
        p.setBaseUrl(c.getBaseUrl());
        p.setApiKey(c.getApiKey());
        p.setApiKeyEnv(c.getApiKeyEnv());
        p.setPriority(c.getPriority() == null ? 100 : c.getPriority());
        p.setMultimodal(c.getMultimodal() != null && c.getMultimodal());
        p.setContextWindow(c.getContextWindow() == null ? 32768 : c.getContextWindow());
        p.setRole(c.getRole() == null ? "NORMAL" : c.getRole());
        p.setCostTier(c.getCostTier() == null ? "MID" : c.getCostTier());
        p.setThinking(parseMap(c.getThinkingConfig()));
        p.setThinkingBudget(c.getThinkingBudget() == null ? 4096 : c.getThinkingBudget());
        return p;
    }

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return Json.MAPPER.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    // ------------------------------------------------------------- 持久化 + VO

    private void validate(ModelConfigSaveReqVO req, boolean embed) {
        if (nz(req.name()).isEmpty() || nz(req.baseUrl()).isEmpty()) {
            throw new ConsoleException("name / baseUrl 必填");
        }
        if (embed && (req.dims() == null || req.dims() <= 0)) {
            throw new ConsoleException("向量模型必须配置 dims（与 Milvus 集合维度一致，修改需重建集合）");
        }
    }

    private void persist(ModelConfigSaveReqVO req, String type) {
        ModelConfigEntity e = mapper.selectById(nz(req.id()));
        boolean create = e == null;
        var row = create ? new ModelConfigEntity() : e;
        if (create) {
            row.setId(Ids.id("mc"));
            row.setConfigType(type);
            row.setEnabled(true);
            row.setApiKey(""); // 允许只配 api_key_env（环境变量注入）
        }
        // apiKey 提交掩码/空 = 保留原密钥
        String newKey = nz(req.apiKey());
        if (!newKey.isEmpty() && !newKey.contains("****")) {
            row.setApiKey(newKey);
        }
        row.setName(nz(req.name()));
        row.setBaseUrl(nz(req.baseUrl()));
        row.setApiKeyEnv(nz(req.apiKeyEnv()));
        row.setPriority(req.priority() == null ? 100 : req.priority());
        row.setMultimodal(req.multimodal() != null && req.multimodal());
        row.setContextWindow(req.contextWindow() == null ? 32768 : req.contextWindow());
        row.setRole(orDefault(req.role(), "NORMAL"));
        row.setCostTier(orDefault(req.costTier(), "MID"));
        row.setThinkingConfig(Json.toJson(req.thinking() == null ? Map.of() : req.thinking()));
        row.setThinkingBudget(req.thinkingBudget() == null ? 4096 : req.thinkingBudget());
        if (req.dims() != null) {
            row.setDims(req.dims());
        } else if (row.getDims() == null) {
            row.setDims(1024);
        }
        if (create) {
            mapper.insert(row);
        } else {
            mapper.update(row);
        }
    }

    private List<ModelConfigVO> toVos(List<ModelConfigEntity> rows) {
        return rows.stream().map(c -> new ModelConfigVO(
                c.getId(), c.getConfigType(), c.getName(), c.getBaseUrl(),
                mask(c.getApiKey()), c.getApiKeyEnv(),
                c.getPriority() == null ? 100 : c.getPriority(),
                c.getMultimodal() != null && c.getMultimodal(),
                c.getContextWindow() == null ? 32768 : c.getContextWindow(),
                c.getRole() == null ? "NORMAL" : c.getRole(),
                c.getCostTier() == null ? "MID" : c.getCostTier(),
                c.getThinkingConfig() == null ? "{}" : c.getThinkingConfig(),
                c.getThinkingBudget() == null ? 4096 : c.getThinkingBudget(),
                c.getDims() == null ? 1024 : c.getDims(),
                c.getEnabled() != null && c.getEnabled())).toList();
    }

    /** 密钥打码：保留前 4 后 4，中间以 **** 代替（短密钥全遮）。 */
    private static String mask(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        return key.length() <= 8 ? "****" : key.substring(0, 4) + "****" + key.substring(key.length() - 4);
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    private static String orDefault(String s, String def) {
        return s == null || s.isBlank() ? def : s.trim();
    }
}
