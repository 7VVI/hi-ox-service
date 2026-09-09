package com.hiox.server.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.hiox.agent.event.EventChannel;
import org.mybatis.spring.annotation.MapperScan;
import com.hiox.agent.hook.AuditToolHook;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.loop.TurnEngine;
import com.hiox.agent.pipeline.PreprocessPipeline;
import com.hiox.agent.pipeline.steps.EvidencePrefetchStep;
import com.hiox.agent.pipeline.steps.NormalizeStep;
import com.hiox.agent.pipeline.steps.RuleRouteStep;
import com.hiox.agent.pipeline.steps.SensitiveFilterStep;
import com.hiox.agent.pipeline.steps.SlotCoreferenceRewriteStep;
import com.hiox.agent.retrieve.Retriever;
import com.hiox.agent.rollout.FileRolloutStore;
import com.hiox.agent.rollout.RolloutStore;
import com.hiox.agent.session.FileSessionRepository;
import com.hiox.agent.session.SessionRepository;
import com.hiox.agent.tool.SandboxedToolExecutor;
import com.hiox.agent.tool.Tool;
import com.hiox.agent.tool.ToolRegistry;
import com.hiox.common.spi.Capability;
import com.hiox.media.asr.AsrDispatcher;
import com.hiox.media.asr.AsrProvider;
import com.hiox.media.asr.EchoMockAsrProvider;
import com.hiox.media.asr.ZhiPuAsrProvider;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.embed.EmbeddingClient;
import com.hiox.model.embed.OpenAiCompatEmbeddingClient;
import com.hiox.model.factory.OpenAiProviderProps;
import com.hiox.model.factory.ProviderFactory;
import com.hiox.model.failover.FailoverChain;
import com.hiox.storage.oss.LocalFsObjectStorage;
import com.hiox.storage.oss.MinioObjectStorage;
import com.hiox.storage.oss.ObjectStorage;
import com.hiox.rag.ChunkStore;
import com.hiox.rag.InMemoryChunkStore;
import com.hiox.rag.IngestService;
import com.hiox.rag.parse.OcrClient;
import com.hiox.rag.parse.PaddleOcrClient;
import com.hiox.server.model.FakeStreamingChatClient;
import com.hiox.storage.mysql.MySqlCatalogRepositories;
import com.hiox.storage.mysql.MySqlChunkStore;
import com.hiox.storage.mysql.MySqlDatabase;
import com.hiox.storage.mysql.MySqlRolloutStore;
import com.hiox.storage.mysql.MySqlSessionRepository;
import com.hiox.storage.mysql.MySqlKeywordRetriever;
import com.hiox.agent.title.LlmTitleGenerator;
import com.hiox.agent.title.TruncateTitleGenerator;
import com.hiox.server.service.FaqIngestService;
import com.hiox.server.service.TitleService;
import com.hiox.storage.milvus.MilvusFaqStore;
import com.hiox.storage.milvus.MilvusFaqRetriever;
import com.hiox.storage.milvus.MilvusKbChunkStore;
import com.hiox.storage.milvus.MilvusKbChunkRetriever;
import com.hiox.tools.catalog.InMemoryProductRepository;
import com.hiox.tools.catalog.ProductCatalogTool;
import com.hiox.tools.catalog.ProductRepository;
import com.hiox.tools.kb.KnowledgeSearchTool;
import com.hiox.tools.search.SearchEngineProvider;
import com.hiox.tools.search.TavilySearchEngine;
import com.hiox.tools.search.WebSearchTool;
import com.hiox.tools.search.ZhiPuWebSearchEngine;
import com.hiox.tools.service.AskClarifyTool;
// import com.hiox.tools.service.CreateTicketTool; // 一期不接工单系统
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Harness 总装配。所有存储能力按 hiox.store.mode / hiox.oss.mode 分支：
 *   memory + local   → 开箱即跑（默认，零外部依赖）
 *   memory + local   → 开箱即跑（默认，零外部依赖）
 *   mysql + minio    → 云服务生产形态（会话/事件/知识库/目录持久化，资产进私有桶）
 * 向量统一在 Milvus（FAQ 问答 + KB 分块），MySQL 只做业务数据与关键词召回。
 */
@Configuration
@MapperScan("com.hiox.storage.mysql.mapper")
public class HarnessConfig {

    private static final Logger log = LoggerFactory.getLogger(HarnessConfig.class);

    /** MyBatis-Plus 分页插件：物理分页 + 自动 count，替代手写 LIMIT/OFFSET。 */
    @Bean
    public com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor mybatisPlusInterceptor() {
        com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor interceptor =
                new com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor(
                com.baomidou.mybatisplus.annotation.DbType.MYSQL));
        return interceptor;
    }

    // ============================== 配置绑定 ==============================

    public static class ModelChainSettings {
        private List<OpenAiProviderProps> providers = new ArrayList<>();
        private long firstTokenTimeoutMs = 8000;
        private long idleTimeoutMs = 30000;

        public List<OpenAiProviderProps> getProviders() { return providers; }
        public void setProviders(List<OpenAiProviderProps> p) { this.providers = p; }
        public long getFirstTokenTimeoutMs() { return firstTokenTimeoutMs; }
        public void setFirstTokenTimeoutMs(long v) { this.firstTokenTimeoutMs = v; }
        public long getIdleTimeoutMs() { return idleTimeoutMs; }
        public void setIdleTimeoutMs(long v) { this.idleTimeoutMs = v; }
    }

    @Bean
    @ConfigurationProperties(prefix = "hiox.models")
    public ModelChainSettings modelChainSettings() { return new ModelChainSettings(); }

    /** 嵌入服务配置（可选）：FAQ 问答与 KB 分块向量化使用（向量统一存 Milvus）。 */
    public static class EmbedSettings {
        private String baseUrl = "";
        private String model = "";
        private String apiKeyEnv = "";
        private int dims = 1024;

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String v) { this.baseUrl = v; }
        public String getModel() { return model; }
        public void setModel(String v) { this.model = v; }
        public String getApiKeyEnv() { return apiKeyEnv; }
        public void setApiKeyEnv(String v) { this.apiKeyEnv = v; }
        public int getDims() { return dims; }
        public void setDims(int v) { this.dims = v; }

        public boolean configured() {
            return baseUrl != null && !baseUrl.isBlank() && model != null && !model.isBlank();
        }
    }

    @Bean
    @ConfigurationProperties(prefix = "hiox.embed")
    public EmbedSettings embedSettings() { return new EmbedSettings(); }

    /** 对象存储（MinIO）配置。 */
    public static class OssSettings {
        private String mode = "local";
        private Minio minio = new Minio();

        public String getMode() { return mode; }
        public void setMode(String m) { this.mode = m; }
        public Minio getMinio() { return minio; }
        public void setMinio(Minio m) { this.minio = m; }

        public static class Minio {
            private String endpoint = "http://localhost:9000";
            private String accessKeyEnv = "MINIO_ACCESS_KEY";
            private String secretKeyEnv = "MINIO_SECRET_KEY";
            private String bucket = "hiox-assets";
            private String publicEndpoint = "";
            private int presignSeconds = 900;

            public String getEndpoint() { return endpoint; }
            public void setEndpoint(String v) { this.endpoint = v; }
            public String getAccessKeyEnv() { return accessKeyEnv; }
            public void setAccessKeyEnv(String v) { this.accessKeyEnv = v; }
            public String getSecretKeyEnv() { return secretKeyEnv; }
            public void setSecretKeyEnv(String v) { this.secretKeyEnv = v; }
            public String getBucket() { return bucket; }
            public void setBucket(String v) { this.bucket = v; }
            public String getPublicEndpoint() { return publicEndpoint; }
            public void setPublicEndpoint(String v) { this.publicEndpoint = v; }
            public int getPresignSeconds() { return presignSeconds; }
            public void setPresignSeconds(int v) { this.presignSeconds = v; }
        }
    }

    @Bean
    @ConfigurationProperties(prefix = "hiox.oss")
    public OssSettings ossSettings() { return new OssSettings(); }

    @Value("${hiox.storage.rollouts-dir}")
    private String rolloutsDir;

    @Value("${hiox.storage.uploads-dir}")
    private String uploadsDir;

    @Value("${hiox.storage.sessions-dir:./data/sessions}")
    private String sessionsDir;

    @Value("${hiox.skills-dir:./skills}")
    private String skillsDir;

    @Value("${hiox.store.mode:memory}")
    private String storeMode;

    // ============================== 内核 ==============================

    @Bean
    public ExtensionRegistry extensionRegistry() {
        return new ExtensionRegistry();
    }

    // ---------- MySQL（仅 mysql 模式装配） ----------

    /** MySQL 连接池（HikariCP 统一托管；内存模式惰性建连，不阻塞启动）。 */
    @Bean(destroyMethod = "close")
    public HikariDataSource hioxMysqlDataSource(
            @Value("${hiox.store.mysql.url}") String url,
            @Value("${hiox.store.mysql.username}") String user,
            @Value("${hiox.store.mysql.password}") String password,
            @Value("${hiox.store.mysql.max-pool:10}") int maxPool) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(Math.max(2, maxPool));
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(5_000);
        cfg.setInitializationFailTimeout(-1);   // 惰性：首连失败不阻塞启动（内存模式不连 MySQL）
        cfg.setPoolName("hiox-mysql");
        return new HikariDataSource(cfg);
    }

    @Bean
    @ConditionalOnProperty(name = "hiox.store.mode", havingValue = "mysql")
    public MySqlDatabase mysqlDatabase(HikariDataSource hioxMysqlDataSource,
            @Value("${hiox.store.mysql.auto-schema:true}") boolean autoSchema) {
        var db = new MySqlDatabase(hioxMysqlDataSource);
        if (autoSchema) {
            db.installBuiltinSchema(MySqlDatabase.class);
        }
        return db;
    }

    // ---------- 对象存储 ----------

    @Bean
    public ObjectStorage objectStorage(OssSettings oss) {
        if ("minio".equalsIgnoreCase(oss.getMode())) {
            var m = oss.getMinio();
            var ak = System.getenv(m.getAccessKeyEnv());
            var sk = System.getenv(m.getSecretKeyEnv());
            if (ak == null || sk == null || ak.isBlank() || sk.isBlank()) {
                throw new IllegalStateException("oss.mode=minio 需要 " + m.getAccessKeyEnv()
                        + " / " + m.getSecretKeyEnv() + " 环境变量");
            }
            log.info("[oss] MinIO 对象存储就绪: {} bucket={}", m.getEndpoint(), m.getBucket());
            return new MinioObjectStorage(m.getEndpoint(), ak, sk, m.getBucket(),
                    m.getPresignSeconds(), m.getPublicEndpoint());
        }
        log.info("[oss] 本地磁盘对象存储: {}", uploadsDir);
        return new LocalFsObjectStorage(Path.of(uploadsDir));
    }

    // ---------- 会话 / 事件流水 ----------

    @Bean
    public SessionRepository sessionRepository(ObjectProvider<MySqlDatabase> db,
                                               com.hiox.storage.mysql.mapper.ConversationMapper conversationMapper,
                                               com.hiox.storage.mysql.mapper.ConversationHistoryMapper historyMapper,
                                               org.springframework.transaction.support.TransactionTemplate tx) {
        MySqlDatabase mysql = db.getIfAvailable();
        if (mysql != null) {
            log.info("[store] 会话持久化：MySQL（MyBatis-Plus）");
            return new MySqlSessionRepository(conversationMapper, historyMapper, tx);
        }
        log.info("[store] 会话持久化：文件快照 {}", sessionsDir);
        return new FileSessionRepository(Path.of(sessionsDir));
    }

    @Bean
    public RolloutStore rolloutStore(ObjectProvider<MySqlDatabase> db,
                                     com.hiox.storage.mysql.mapper.RolloutEventMapper rolloutMapper) {
        MySqlDatabase mysql = db.getIfAvailable();
        if (mysql != null) {
            log.info("[store] 事件流水：MySQL rollout_event（MyBatis-Plus）");
            return new MySqlRolloutStore(rolloutMapper);
        }
        return new FileRolloutStore(Path.of(rolloutsDir));
    }

    @Bean
    public EventChannel eventChannel(RolloutStore store) {
        return new EventChannel(store);
    }

    // ---------- 知识库 RAG ----------

    private record DemoKb() {
        static final Object[][] DOCS = {
                {"D55", "HT-2000 操作手册 v3.2", """
                        [page:1]
                        HT-2000 航测无人机使用说明。

                        电池与续航：标配 5200mAh 智能电池，正常作业条件下续航约 45 分钟，
                        抗风 5 级时续航下降约 20%。建议作业前将电池预热至 15℃ 以上。

                        [page:2]
                        安装步骤：先安装机臂并锁紧，再接入云台与镜头，最后校准指南针；
                        首飞前务必执行返航点标定。
                        """},
                {"D56", "R90 固件升级说明 v1.4", """
                        [page:1]
                        R90 固件升级步骤：备份配置 → 官网下载 v1.4 固件包 → Web 控制台上传 →
                        断电重启。升级过程切勿断电，否则可能导致接收机无法启动。
                        """},
                {"D60", "CORS 账号申请流程", """
                        [page:1]
                        企业用户申请 CORS 账号：营业执照扫描件、测绘资质证书、经办人身份证，
                        发送至 support@haiou-cehui.com，3 个工作日内开通。
                        """}
        };
    }

    /** Milvus 连接与集合配置。鉴权参数预留：未开启鉴权时 username/password 留空。 */
    public static class MilvusSettings {
        private String host = "";
        private int port = 19530;
        private String collection = "faq_knowledge";
        /** KB 分块向量集合（与 FAQ 集合分离，可独立重建）。 */
        private String kbCollection = "kb_knowledge";
        private String username = "";
        private String password = "";

        public String getHost() { return host; }
        public void setHost(String host) { this.host = host; }
        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }
        public String getCollection() { return collection; }
        public void setCollection(String collection) { this.collection = collection; }
        public String getKbCollection() { return kbCollection; }
        public void setKbCollection(String kbCollection) { this.kbCollection = kbCollection; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }

        public boolean configured() {
            return host != null && !host.isBlank();
        }
    }

    @Bean
    @ConfigurationProperties(prefix = "hiox.milvus")
    public MilvusSettings milvusSettings() { return new MilvusSettings(); }

    /** 嵌入客户端（可选）：FAQ 问答与 KB 分块向量化共用（hiox.embed 配齐才创建）。 */
    private EmbeddingClient embeddingOrNull(EmbedSettings embed) {
        return embed.configured()
                ? new OpenAiCompatEmbeddingClient(embed.getBaseUrl(),
                        embed.getApiKeyEnv() == null ? ""
                                : java.util.Objects.requireNonNullElse(
                                        System.getenv(embed.getApiKeyEnv()), ""),
                        embed.getModel())
                : null;
    }

    /**
     * 可热替换的向量模型客户端：初始委托 = yml hiox.embed（历史行为，可为 null=未配置）；
     * 启动后 ModelConfigService 检测到数据库启用的 EMBED 配置即热替换。
     */
    @Bean
    public com.hiox.server.model.ReloadableEmbeddingClient reloadableEmbeddingClient(EmbedSettings embed) {
        return new com.hiox.server.model.ReloadableEmbeddingClient(embeddingOrNull(embed));
    }

    /** FAQ 知识库：Milvus 集合初始化 + 问答对写入/检索（向量客户端可后台热替换）。 */
    @Bean
    public MilvusFaqStore milvusFaqStore(MilvusSettings milvus, EmbedSettings embed,
                                         com.hiox.server.model.ReloadableEmbeddingClient embedding) {
        if (milvus.configured()) {
            log.info("[milvus] FAQ 向量检索就绪（向量客户端由「模型管理」配置驱动）");
        }
        return new MilvusFaqStore(milvus.getHost(), milvus.getPort(), milvus.getUsername(),
                milvus.getPassword(), embed.getDims(), embedding);
    }

    /** KB 知识块向量镜像：MySQL 摄取事务提交后同步分块向量（向量客户端可后台热替换）。 */
    @Bean
    public MilvusKbChunkStore milvusKbChunkStore(MilvusSettings milvus, EmbedSettings embed,
                                                 com.hiox.server.model.ReloadableEmbeddingClient embedding) {
        return new MilvusKbChunkStore(milvus.getHost(), milvus.getPort(), milvus.getUsername(),
                milvus.getPassword(), embed.getDims(), embedding, milvus.getKbCollection());
    }

    @Bean
    public com.hiox.storage.mysql.leaf.LeafIdGenerator leafIdGenerator(
            HikariDataSource hioxMysqlDataSource,
            @Value("${hiox.leaf.step:200}") int defaultStep) {
        log.info("[leaf] 号段发号器就绪（默认步长 {}）", defaultStep);
        return new com.hiox.storage.mysql.leaf.LeafIdGenerator(hioxMysqlDataSource, defaultStep);
    }

    @Bean
    public ChunkStore chunkStore(ObjectProvider<MySqlDatabase> db,
                                 com.hiox.storage.mysql.mapper.KbChunkMapper kbChunkMapper,
                                 com.hiox.storage.mysql.mapper.KbDocumentMapper kbDocumentMapper,
                                 org.springframework.transaction.support.TransactionTemplate tx,
                                 ObjectProvider<MilvusKbChunkStore> kbVectorStore,
                                 com.hiox.storage.mysql.leaf.LeafIdGenerator leafIdGenerator,
                                 @Value("${hiox.store.mysql.seed-demo-data:true}") boolean seedDemo) {
        MySqlDatabase mysql = db.getIfAvailable();
        ChunkStore store = mysql != null
                ? new MySqlChunkStore(kbChunkMapper, kbDocumentMapper, tx,
                        kbVectorStore.getIfAvailable(), leafIdGenerator)
                : new InMemoryChunkStore();

        boolean emptySeedable = seedDemo && store.count() == 0;
        if (emptySeedable || mysql == null) {
            var ingest = new IngestService(store);
            for (Object[] d : DemoKb.DOCS) {
                ingest.ingestText((String) d[0], (String) d[1], (String) d[2]);
            }
        }
        log.info("[rag] chunk store = {}, chunks={}",
                mysql != null ? "MySQL kb_chunk" : "in-memory", store.count());
        return store;
    }

    @Bean
    public IngestService ingestService(ChunkStore store, OcrClient ocr) {
        return new IngestService(store, com.hiox.rag.Chunker.defaults(), ocr);
    }

    @Bean
    public OcrClient ocrClient(@Value("${hiox.ocr.url:}") String ocrUrl) {
        var client = new PaddleOcrClient(ocrUrl);
        if (!client.configured()) {
            log.info("[ocr] 未配置 PADDLE_OCR_URL —— 扫描件识别关闭");
        }
        return client;
    }

    // ---------- 目录白名单（产品卡片/文档下载的数据源） ----------

    @Bean
    public ProductRepository productRepository(ObjectProvider<MySqlDatabase> db,
                                               com.hiox.storage.mysql.mapper.ProductMapper productMapper) {
        MySqlDatabase mysql = db.getIfAvailable();
        if (mysql != null) {
            return new MySqlCatalogRepositories.Products(productMapper);
        }
        return new InMemoryProductRepository().seedDefaults();
    }

    // 一期不做技术文档推送：DocumentDeliveryTool / DocumentPlaceholderResolver /
    // SupportDocRepository 未装配（类保留，二期恢复注册即可）。

    // ---------- 模型链 / fake ----------

    /**
     * 可热替换的模型客户端：初始委托 = yml providers（历史行为）或 fake 演示模型；
     * 启动后 ModelConfigService 检测到数据库启用的 CHAT 配置即热替换为 DB 兜底链。
     */
    @Bean
    public com.hiox.server.model.ReloadableChatModelClient chatModelClient(
            ModelChainSettings settings,
            ExtensionRegistry registry,
            @Value("${hiox.dev.fake-model:true}") boolean fakeEnabled) {
        // 未配置密钥的成员视为不可用（占位写法保留，云上通过环境变量注入）
        var usable = settings.getProviders().stream()
                .filter(p -> {
                    String k = p.resolvedApiKey(System::getenv);
                    return k != null && !k.isBlank();
                })
                .toList();
        ChatModelClient initial;
        if (!usable.isEmpty()) {
            FailoverChain chain = ProviderFactory.buildChain(usable, System::getenv);
            registry.registerExplicit(chain, ChatModelClient.class, 10, "*", "model.failover-chain");
            log.info("[harness] yml 模型兜底链就绪（DB 配置优先生效）: {}",
                    chain.members().stream().map(m -> m.name()).toList());
            initial = chain;
        } else {
            if (!settings.getProviders().isEmpty()) {
                log.warn("[harness] 已声明 {} 个模型供应商但均缺少 API Key 环境变量", settings.getProviders().size());
            }
            if (!fakeEnabled) {
                throw new IllegalStateException("未配置任何可用模型供应商且 hiox.dev.fake-model=false");
            }
            var fake = new FakeStreamingChatClient();
            registry.registerExplicit(fake, ChatModelClient.class, 50, "*", "dev.fake-model");
            log.warn("[harness] 使用内置演示模型 FakeStreamingChatClient");
            initial = fake;
        }
        return new com.hiox.server.model.ReloadableChatModelClient(initial);
    }

    // ---------- 工具 ----------

    @Bean
    public ToolRegistry toolRegistry(ExtensionRegistry registry,
                                     ProductRepository productRepo,
                                     com.hiox.agent.skill.SkillRegistry skills) {
        SearchEngineProvider tavily = new TavilySearchEngine();
        SearchEngineProvider zhiPu = new ZhiPuWebSearchEngine();

        safelyRegister(registry, new KnowledgeSearchTool(registry));
//        safelyRegister(registry, new ProductCatalogTool(productRepo));
        safelyRegister(registry, tavily);
        safelyRegister(registry, zhiPu);
        safelyRegister(registry, new AskClarifyTool());
        // 一期不接工单系统：create_ticket 停用，无法解决时引导服务热线（二期恢复注册即可）
        // safelyRegister(registry, new CreateTicketTool());
        safelyRegister(registry, new AuditToolHook());

        var tools = new ToolRegistry();
        for (Tool t : registry.all(Tool.class)) {
            tools.register(t);
        }
        tools.register(new WebSearchTool(List.of(tavily, zhiPu), 5000));
        // 渐进披露：技能目录/加载/细则读取（无技能时不注册，避免幽灵工具）
        if (!skills.isEmpty()) {
            tools.register(new com.hiox.agent.skill.SkillTool(skills));
            tools.register(new com.hiox.agent.skill.ReadSkillFileTool(skills));
        }
        log.info("[harness] 工具就绪: {}", tools.declarations().stream().map(d -> d.name()).toList());
        return tools;
    }

    @Bean
    public com.hiox.agent.skill.SkillRegistry skillRegistry() {
        var reg = new com.hiox.agent.skill.SkillRegistry(Path.of(skillsDir));
        if (!reg.isEmpty()) {
            log.info("[harness] skills: {}", reg.all().stream()
                    .map(com.hiox.agent.skill.Skill::name).toList());
        }
        return reg;
    }

    private static void safelyRegister(ExtensionRegistry reg, Object bean) {
        if (bean.getClass().getAnnotation(Capability.class) == null) {
            throw new IllegalArgumentException(bean.getClass() + " 缺少 @Capability 声明");
        }
        reg.register(bean);
    }

    // ---------- ASR ----------

    @Bean
    public AsrDispatcher asrDispatcher(ExtensionRegistry registry) {
        safelyRegister(registry, new ZhiPuAsrProvider());
        safelyRegister(registry, new EchoMockAsrProvider());
        return new AsrDispatcher(registry.all(AsrProvider.class));
    }

    // ---------- 会话标题 ----------

    @Bean
    public TitleService titleService(SessionRepository sessions, ChatModelClient modelChain,
                                     ExtensionRegistry registry) {
        var llm = new LlmTitleGenerator(modelChain);
        var truncate = new TruncateTitleGenerator();
        safelyRegister(registry, llm);
        safelyRegister(registry, truncate);
        log.info("[harness] 标题生成: {} → {}（失败/熔断滑落）", llm.name(), truncate.name());
        return new TitleService(sessions, List.of(llm, truncate));
    }

    // ---------- FAQ 知识库（Milvus） ----------

    @Bean
    public FaqIngestService faqIngestService(MilvusFaqStore store,
            @Value("${hiox.faq.docs-dir:./docs/faq}") String docsDir,
            @Value("${hiox.faq.auto-ingest:true}") boolean autoIngest) {
        return new FaqIngestService(store, docsDir, autoIngest);
    }

    // ---------- 引擎（含混合检索注册） ----------

    @Bean
    public TurnEngine turnEngine(SessionRepository sessions, EventChannel channel,
                                 ChatModelClient modelChain, ToolRegistry tools,
                                 ExtensionRegistry registry,
                                 MilvusFaqStore milvusFaqStore,
                                 MilvusKbChunkStore milvusKbChunkStore,
                                 ObjectProvider<MySqlDatabase> mysql, EmbedSettings embedSettings,
                                 com.hiox.agent.skill.SkillRegistry skills,
                                 @Value("${hiox.turn.max-model-rounds:8}") int maxRounds,
                                 @Value("${hiox.turn.wall-clock-seconds:180}") long wallClockSec,
                                 @Value("${hiox.turn.first-token-timeout-seconds:8}") long firstTokSec,
                                 @Value("${hiox.turn.input-token-budget:24000}") int inputBudget,
                                 @Value("${hiox.rag.prefetch-top-n:5}") int ragTopN,
                                 @Value("${hiox.rag.prefetch-budget-ms:1500}") long ragBudgetMs) {

        // 一期检索主力：Milvus FAQ 向量检索（Retriever 扩展点，优先级 20）
        if (milvusFaqStore.available()) {
            registry.registerExplicit(new MilvusFaqRetriever(milvusFaqStore),
                    Retriever.class, 20, "*", "rag.milvus-faq");
            log.info("[harness] Milvus FAQ 检索器已注册（一期主力）");
        }

        // KB 分块语义检索：Milvus kb_knowledge（优先级 25，介于 FAQ 问答与关键词之间）
        if (milvusKbChunkStore.available()) {
            // 启用库过滤：禁用知识库的文档不参与向量召回（每轮一次小查询，无需缓存）
            MySqlDatabase kbDb = mysql.getIfAvailable();
            registry.registerExplicit(
                    new MilvusKbChunkRetriever(milvusKbChunkStore,
                            kbDb == null ? null : () -> new java.util.HashSet<>(kbDb.enabledLibraryDocIds())),
                    Retriever.class, 25, "*", "rag.milvus-kb");
            log.info("[harness] Milvus KB 分块检索器已注册");
        }

        // MySQL 关键词检索（FULLTEXT ngram）：MySQL 为纯文本召回，向量统一在 Milvus
        MySqlDatabase database = mysql.getIfAvailable();
        if (database != null) {
            registry.registerExplicit(new MySqlKeywordRetriever(database),
                    Retriever.class, 30, "*", "rag.mysql-keyword");
        }

        PreprocessPipeline pipeline = new PreprocessPipeline(List.of(
                new NormalizeStep(),
                new SensitiveFilterStep(),
                new SlotCoreferenceRewriteStep(),
                new RuleRouteStep(),
                new EvidencePrefetchStep(registry, ragTopN, Duration.ofMillis(ragBudgetMs))));

        var policies = new TurnEngine.Policies(maxRounds,
                Duration.ofSeconds(wallClockSec), Duration.ofSeconds(firstTokSec), inputBudget);
        return new TurnEngine(sessions, channel, modelChain, tools,
                new SandboxedToolExecutor(tools), pipeline, registry, policies, skills);
    }
}
