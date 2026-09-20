package com.hiox.server.service.console.impl;

import com.hiox.common.Ids;
import com.hiox.common.Json;
import com.hiox.common.util.Digests;
import com.hiox.model.embed.EmbeddingClient;
import com.hiox.model.embed.OpenAiCompatEmbeddingClient;
import com.hiox.model.factory.OpenAiProviderProps;
import com.hiox.model.factory.ProviderFactory;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.rerank.HttpRerankClient;
import com.hiox.storage.mysql.vo.ModelConfigSaveReqVO;
import com.hiox.storage.mysql.vo.ModelConfigVO;
import com.hiox.storage.mysql.vo.ModelReloadVO;
import com.hiox.server.model.FakeStreamingChatClient;
import com.hiox.server.model.ReloadableChatModelClient;
import com.hiox.server.model.ReloadableRerankClient;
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
 * 对话模型仅来自 DB（大语言模型，按优先级链异常自动降级）；无启用配置时回退 fake 演示模型。
 * 重排模型（Rerank）驱动检索融合精排，未配置时融合退化为 RRF 排序。
 */
@Service
public class ModelConfigServiceImpl implements ModelConfigService {

    private static final Logger log = LoggerFactory.getLogger(ModelConfigServiceImpl.class);
    private static final String TYPE_CHAT = "CHAT";
    private static final String TYPE_EMBED = "EMBED";
    private static final String TYPE_RERANK = "Rerank";

    private final ModelConfigMapper mapper;
    private final ReloadableChatModelClient reloadableChat;
    private final ReloadableEmbeddingClient reloadableEmbedding;
    private final ReloadableRerankClient reloadableRerank;
    private final com.hiox.server.model.EmbeddingManager embeddingManager;
    private final boolean fakeEnabled;

    public ModelConfigServiceImpl(ModelConfigMapper mapper,
                                  ReloadableChatModelClient reloadableChat,
                                  ReloadableEmbeddingClient reloadableEmbedding,
                                  ReloadableRerankClient reloadableRerank,
                                  com.hiox.server.model.EmbeddingManager embeddingManager,
                                  @Value("${hiox.dev.fake-model:true}") boolean fakeEnabled) {
        this.mapper = mapper;
        this.reloadableChat = reloadableChat;
        this.reloadableEmbedding = reloadableEmbedding;
        this.reloadableRerank = reloadableRerank;
        this.embeddingManager = embeddingManager;
        this.fakeEnabled = fakeEnabled;
    }

    /** 启动即把 DB 启用配置热替换进客户端（与 HarnessConfig 初始加载同源，等幂）。 */
    @jakarta.annotation.PostConstruct
    void reloadFromDatabaseOnStartup() {
        try {
            reloadChat();
            reloadEmbedding();
            reloadRerank();
        } catch (Exception e) {
            log.warn("[model] 启动时 DB 配置加载失败，保持初始链: {}", e.toString());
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

    @Override
    public List<ModelConfigVO> listRerank() {
        return toVos(mapper.selectByType(TYPE_RERANK));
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
    public ModelReloadVO saveRerank(ModelConfigSaveReqVO req) {
        validate(req, false);
        persist(req, TYPE_RERANK);
        return reloadRerank();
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
            case TYPE_RERANK -> reloadRerank();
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
            case TYPE_RERANK -> reloadRerank();
            default -> reloadChat();
        };
    }

    // ------------------------------------------------------------- 连通性测试

    /**
     * 真实连通性测试：按该条配置临时构建客户端（不影响在线链），发起一次最小请求。
     * 对话模型=一轮极短生成（关闭思考、限 16 token）；向量模型=短文本向量化并校验维度。
     */
    @Override
    public com.hiox.storage.mysql.vo.ModelTestVO test(String id) {
        ModelConfigEntity cfg = mapper.selectById(id);
        if (cfg == null) {
            return new com.hiox.storage.mysql.vo.ModelTestVO(false, 0, "", "配置不存在");
        }
        String model = cfg.getName();
        long t0 = System.currentTimeMillis();
        try {
            if (TYPE_EMBED.equals(cfg.getConfigType())) {
                int dims = testEmbedding(cfg);
                long ms = System.currentTimeMillis() - t0;
                return new com.hiox.storage.mysql.vo.ModelTestVO(true, ms, model,
                        "连接正常（向量维度 " + dims + "）");
            }
            if (TYPE_RERANK.equals(cfg.getConfigType())) {
                testRerank(cfg);
                long ms = System.currentTimeMillis() - t0;
                return new com.hiox.storage.mysql.vo.ModelTestVO(true, ms, model,
                        "连接正常，重排服务已响应");
            }
            testChat(cfg);
            long ms = System.currentTimeMillis() - t0;
            return new com.hiox.storage.mysql.vo.ModelTestVO(true, ms, model, "连接正常，模型已响应");
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            return new com.hiox.storage.mysql.vo.ModelTestVO(false, ms, model, rootMessage(e));
        }
    }

    /** 对话模型：临时客户端跑一轮极短生成，收到首个内容增量即视为连通。 */
    private void testChat(ModelConfigEntity cfg) throws Exception {
        if (nz(cfg.getApiKey()).isEmpty()) {
            throw new IllegalStateException("未配置 API Key");
        }
        ChatModelClient client = ProviderFactory.buildClient(toProps(cfg));
        var req = new com.hiox.model.chat.ChatRequest(
                List.of(com.hiox.model.chat.AgentMessage.user("ping")),
                List.of(), 0.0d, 16,
                // 测试关思考：快且省；该参数形态对 DeepSeek/GLM/通义通用（与标题生成同款）
                Map.of("thinking", Map.of("type", "disabled")));
        var latch = new java.util.concurrent.CountDownLatch(1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var answered = new java.util.concurrent.atomic.AtomicBoolean(false);
        var handle = client.stream(req, java.time.Duration.ofSeconds(15),
                new com.hiox.model.chat.ChatStreamHandler() {
                    @Override
                    public void onEvent(com.hiox.model.chat.ChatEvent event) {
                        if (event instanceof com.hiox.model.chat.ChatEvent.ContentDelta
                                || event instanceof com.hiox.model.chat.ChatEvent.ToolCallReady) {
                            answered.set(true);
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onComplete(com.hiox.model.chat.ModelDescriptor used, com.hiox.model.chat.Usage usage) {
                        latch.countDown();
                    }

                    @Override
                    public void onError(Throwable error) {
                        failure.set(error);
                        latch.countDown();
                    }
                });
        boolean done = latch.await(20, java.util.concurrent.TimeUnit.SECONDS);
        handle.close();
        if (failure.get() != null) {
            throw failure.get() instanceof Exception ex ? ex
                    : new IllegalStateException(rootMessage(failure.get()));
        }
        if (!done) {
            throw new IllegalStateException("测试超时（20s 内未收到模型响应）");
        }
        if (!answered.get()) {
            throw new IllegalStateException("模型已连接但未返回内容，请检查该模型是否可用");
        }
    }

    /** 向量模型：对短文本做一次向量化，返回实际维度（便于与配置 dims 比对）。 */
    private int testEmbedding(ModelConfigEntity cfg) {
        if (nz(cfg.getApiKey()).isEmpty()) {
            throw new IllegalStateException("未配置 API Key");
        }
        var client = new OpenAiCompatEmbeddingClient(nz(cfg.getBaseUrl()),
                nz(cfg.getApiKey()), nz(cfg.getName()));
        float[] v = client.embed("ping");
        if (v == null || v.length == 0) {
            throw new IllegalStateException("向量服务未返回结果");
        }
        return v.length;
    }

    /** 重排模型：对两条短文档做一次重排，要求返回等长分数数组。 */
    private void testRerank(ModelConfigEntity cfg) {
        if (nz(cfg.getApiKey()).isEmpty()) {
            throw new IllegalStateException("未配置 API Key");
        }
        var client = new HttpRerankClient(nz(cfg.getBaseUrl()), nz(cfg.getApiKey()), nz(cfg.getName()));
        double[] scores = client.rerank("如何校准无人机指南针",
                List.of("作业前需校准指南针以获得准确航向", "设备自购买之日起享受一年质保"));
        if (scores.length != 2) {
            throw new IllegalStateException("重排服务返回分数数量不符（期望 2，实际 " + scores.length + "）");
        }
    }

    // ------------------------------------------------------------- 热重载

    /** 从 DB 启用配置重建兜底链并原子替换；无启用配置回退 fake；失败保持旧链不替换。 */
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

    /** 大语言模型仅来自模型管理：启用配置按 priority 升序成链（成员异常自动按优先级降级）；无则 fake。 */
    private ChatModelClient buildChatClient(List<ModelConfigEntity> enabled) {
        if (!enabled.isEmpty()) {
            List<OpenAiProviderProps> props = enabled.stream()
                    .map(ModelConfigServiceImpl::toProps)
                    .toList();
            return ProviderFactory.buildChain(props);
        }
        if (fakeEnabled) {
            return new FakeStreamingChatClient();
        }
        throw new IllegalStateException("模型管理中没有启用的大语言模型，且 hiox.dev.fake-model=false");
    }

    /** 取启用的 EMBED 配置（优先级最小者）重建向量客户端并原子替换；无启用配置置空（向量仅来自模型管理）。
     *  同时清空 EmbeddingManager 缓存——知识库按库路由的客户端下次按新配置重建，杜绝旧客户端被复用。 */
    private synchronized ModelReloadVO reloadEmbedding() {
        embeddingManager.clearCache();
        List<ModelConfigEntity> enabled = mapper.selectByType(TYPE_EMBED).stream()
                .filter(c -> c.getEnabled() != null && c.getEnabled()).toList();
        if (enabled.isEmpty()) {
            reloadableEmbedding.swap(null);
            log.info("[model] 无启用的向量模型配置，向量客户端置空（请先在「模型管理」配置）");
            return new ModelReloadVO(true, "未配置向量模型，向量检索/摄取将不可用");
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

    /** 取启用的 Rerank 配置（优先级最小者）重建重排客户端并原子替换；无启用配置置空（融合退化为 RRF）。 */
    private synchronized ModelReloadVO reloadRerank() {
        List<ModelConfigEntity> enabled = mapper.selectByType(TYPE_RERANK).stream()
                .filter(c -> c.getEnabled() != null && c.getEnabled()).toList();
        if (enabled.isEmpty()) {
            reloadableRerank.swap(null);
            log.info("[model] 无启用的重排模型配置，检索融合退化为 RRF 排序");
            return new ModelReloadVO(true, "未配置重排模型，检索融合使用 RRF 排序");
        }
        try {
            ModelConfigEntity cfg = enabled.stream()
                    .min(Comparator.comparingInt(c ->
                            c.getPriority() == null ? Integer.MAX_VALUE : c.getPriority()))
                    .orElseThrow();
            var client = new HttpRerankClient(nz(cfg.getBaseUrl()), resolveKey(cfg), nz(cfg.getName()));
            reloadableRerank.swap(client);
            log.info("[model] 重排模型已热更新: {}", cfg.getName());
            return new ModelReloadVO(true, "重排模型已热更新（" + cfg.getName() + "）");
        } catch (Exception e) {
            log.warn("[model] 重排模型热更新失败，保持旧客户端: {}", e.toString());
            return new ModelReloadVO(false, "热更新失败，已保持旧客户端：" + e.getMessage());
        }
    }

    private static String resolveKey(ModelConfigEntity cfg) {
        return cfg.getApiKey() == null ? "" : cfg.getApiKey();
    }

    /** DB 行 → 供应商规格（HarnessConfig 启动建链与热重载共用）。 */
    public static OpenAiProviderProps toProps(ModelConfigEntity c) {
        var p = new OpenAiProviderProps();
        p.setName(c.getName());
        p.setBaseUrl(c.getBaseUrl());
        p.setApiKey(c.getApiKey());
        p.setApiFormat(c.getApiFormat());
        p.setPriority(c.getPriority() == null ? 100 : c.getPriority());
        p.setMultimodal(c.getMultimodal() != null && c.getMultimodal());
        p.setContextWindow(c.getContextWindow() == null ? 32768 : c.getContextWindow());
        p.setMaxOutputTokens(c.getMaxOutputTokens());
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
        row.setApiFormat(orDefault(req.apiFormat(), "OPENAI_CHAT_COMPLETIONS"));
        row.setPriority(req.priority() == null ? 100 : req.priority());
        row.setMultimodal(req.multimodal() != null && req.multimodal());
        row.setContextWindow(req.contextWindow() == null ? 32768 : req.contextWindow());
        // 空 = 不限制输出长度（存 NULL）
        row.setMaxOutputTokens(req.maxOutputTokens() != null && req.maxOutputTokens() > 0
                ? req.maxOutputTokens() : null);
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
                mask(c.getApiKey()), c.getApiFormat(),
                c.getPriority() == null ? 100 : c.getPriority(),
                c.getMultimodal() != null && c.getMultimodal(),
                c.getContextWindow() == null ? 32768 : c.getContextWindow(),
                c.getMaxOutputTokens(),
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

    /** 取根因信息：测试失败时给用户可读原因（鉴权/端点/超时等）。 */
    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        return cur.getClass().getSimpleName() + (msg == null || msg.isBlank() ? "" : "：" + msg);
    }

    private static String orDefault(String s, String def) {
        return s == null || s.isBlank() ? def : s.trim();
    }
}
