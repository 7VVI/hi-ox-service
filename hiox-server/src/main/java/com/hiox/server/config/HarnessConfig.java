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
import com.hiox.agent.title.LlmTitleGenerator;
import com.hiox.agent.title.TruncateTitleGenerator;
import com.hiox.server.service.TitleService;
import com.hiox.storage.milvus.MilvusFaqStore;
import com.hiox.storage.milvus.MilvusKbChunkStore;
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

    /** MySQL 连接池（HikariCP 统一托管；内存模式惰性建连，不阻塞启动）。
     *  @Primary 容器内可能有第二个 DataSource（pgvector），MyBatis/@MapperScan 固定用本数据源。 */
    @Bean(destroyMethod = "close")
    @org.springframework.context.annotation.Primary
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
                                               org.springframework.transaction.support.TransactionTemplate tx) {
        MySqlDatabase mysql = db.getIfAvailable();
        if (mysql != null) {
            log.info("[store] 会话持久化：MySQL（MyBatis-Plus，仅元数据）");
            return new MySqlSessionRepository(conversationMapper, tx);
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

    /** 知识图谱 + Wiki 配置（hiox.graph.*）：Neo4j 连接与抽取/生成参数。 */
    public static class GraphSettings {
        /** 总开关：false 时图谱抽取/检索与 Wiki 生成全部静默跳过（Neo4j 未部署的降级形态）。 */
        private boolean enabled = false;
        private Neo4j neo4j = new Neo4j();
        private Extract extract = new Extract();
        private Wiki wiki = new Wiki();

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public Neo4j getNeo4j() { return neo4j; }
        public void setNeo4j(Neo4j neo4j) { this.neo4j = neo4j; }
        public Extract getExtract() { return extract; }
        public void setExtract(Extract extract) { this.extract = extract; }
        public Wiki getWiki() { return wiki; }
        public void setWiki(Wiki wiki) { this.wiki = wiki; }

        public static class Neo4j {
            private String uri = "";
            private String username = "neo4j";
            private String password = "";

            public String getUri() { return uri; }
            public void setUri(String uri) { this.uri = uri; }
            public String getUsername() { return username; }
            public void setUsername(String username) { this.username = username; }
            public String getPassword() { return password; }
            public void setPassword(String password) { this.password = password; }
        }

        public static class Extract {
            private int concurrency = 2;
            private int maxChunksPerDoc = 200;
            private long llmTimeoutSeconds = 60;

            public int getConcurrency() { return concurrency; }
            public void setConcurrency(int concurrency) { this.concurrency = concurrency; }
            public int getMaxChunksPerDoc() { return maxChunksPerDoc; }
            public void setMaxChunksPerDoc(int maxChunksPerDoc) { this.maxChunksPerDoc = maxChunksPerDoc; }
            public long getLlmTimeoutSeconds() { return llmTimeoutSeconds; }
            public void setLlmTimeoutSeconds(long llmTimeoutSeconds) { this.llmTimeoutSeconds = llmTimeoutSeconds; }
        }

        public static class Wiki {
            private int maxEntityPagesPerDoc = 10;
            private long llmTimeoutSeconds = 90;

            public int getMaxEntityPagesPerDoc() { return maxEntityPagesPerDoc; }
            public void setMaxEntityPagesPerDoc(int maxEntityPagesPerDoc) { this.maxEntityPagesPerDoc = maxEntityPagesPerDoc; }
            public long getLlmTimeoutSeconds() { return llmTimeoutSeconds; }
            public void setLlmTimeoutSeconds(long llmTimeoutSeconds) { this.llmTimeoutSeconds = llmTimeoutSeconds; }
        }
    }

    @Bean
    @ConfigurationProperties(prefix = "hiox.graph")
    public GraphSettings graphSettings() { return new GraphSettings(); }

    /** 知识图谱存储（Neo4j Bolt）；enabled=false 时仅构造不连接，各使用方 available() 短路。 */
    @Bean
    public com.hiox.storage.graph.Neo4jGraphStore neo4jGraphStore(GraphSettings graph) {
        return new com.hiox.storage.graph.Neo4jGraphStore(
                graph.getNeo4j().getUri(), graph.getNeo4j().getUsername(), graph.getNeo4j().getPassword());
    }

    // 图谱抽取服务（GraphExtractService）为 @Service 组件，经构造器 @Value 绑定 hiox.graph.extract.* 配置

    /** 向量模型仅来自「模型管理」：可热替换客户端初始为 null（未配置 EMBED 模型时无向量能力）。 */
    @Bean
    public com.hiox.server.model.ReloadableEmbeddingClient reloadableEmbeddingClient() {
        return new com.hiox.server.model.ReloadableEmbeddingClient(null);
    }

    /** 重排模型仅来自「模型管理」：可热替换客户端初始为 null（未配置时融合退化为 RRF 排序）。 */
    @Bean
    public com.hiox.server.model.ReloadableRerankClient reloadableRerankClient() {
        return new com.hiox.server.model.ReloadableRerankClient();
    }

    /** 向量模型管理器：知识库按模型名路由到模型管理配置的 EMBED 客户端。 */
    @Bean
    public com.hiox.server.model.EmbeddingManager embeddingManager(
            com.hiox.server.model.ReloadableEmbeddingClient reloadable,
            com.hiox.storage.mysql.mapper.ModelConfigMapper modelConfigMapper) {
        return new com.hiox.server.model.EmbeddingManager(reloadable, modelConfigMapper);
    }

    /** Milvus 集合向量维度：取模型管理中启用的 EMBED 模型（优先级最前者）的 dims，缺省 1024。 */
    private int embeddingDims(com.hiox.storage.mysql.mapper.ModelConfigMapper mapper) {
        try {
            return mapper.selectByType("EMBED").stream()
                    .filter(c -> c.getEnabled() != null && c.getEnabled())
                    .findFirst()
                    .map(c -> c.getDims() == null ? 1024 : c.getDims())
                    .orElse(1024);
        } catch (Exception e) {
            return 1024;
        }
    }

    /** 向量存储配置：type 决定装配实现（milvus 默认 / pgvector）；pg 为 pgvector 连接参数。 */
    public static class VectorSettings {
        /** 实现类型：milvus | pgvector。 */
        private String type = "milvus";
        private Pg pg = new Pg();

        public String getType() { return type == null || type.isBlank() ? "milvus" : type.trim().toLowerCase(); }
        public void setType(String t) { this.type = t; }
        public Pg getPg() { return pg; }
        public void setPg(Pg pg) { this.pg = pg; }

        public boolean isPgvector() { return "pgvector".equals(getType()); }

        public static class Pg {
            private String url = "jdbc:postgresql://localhost:5432/hiox";
            private String username = "hiox";
            private String password = "";
            private int maxPool = 5;

            public String getUrl() { return url; }
            public void setUrl(String url) { this.url = url; }
            public String getUsername() { return username; }
            public void setUsername(String username) { this.username = username; }
            public String getPassword() { return password; }
            public void setPassword(String password) { this.password = password; }
            public int getMaxPool() { return maxPool; }
            public void setMaxPool(int maxPool) { this.maxPool = maxPool; }
        }
    }

    @Bean
    @ConfigurationProperties(prefix = "hiox.vector")
    public VectorSettings vectorSettings() { return new VectorSettings(); }

    /**
     * pgvector 独立数据源（仅 vector.type=pgvector 时创建）：与 MySQL 主库完全隔离；
     * 惰性首连（initializationFailTimeout=-1），PG 未就绪不阻塞启动。
     * 注意：MySQL 数据源已标 @Primary，MyBatis/@MapperScan 不会歧义。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "hiox.vector.type", havingValue = "pgvector")
    public HikariDataSource hioxPgDataSource(VectorSettings vector) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(vector.getPg().getUrl());
        cfg.setUsername(vector.getPg().getUsername());
        cfg.setPassword(vector.getPg().getPassword());
        cfg.setMaximumPoolSize(Math.max(2, vector.getPg().getMaxPool()));
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(5_000);
        cfg.setInitializationFailTimeout(-1);
        cfg.setPoolName("hiox-pgvector");
        return new HikariDataSource(cfg);
    }

    /** FAQ 知识库向量存储：milvus/pgvector 按 hiox.vector.type 装配（向量客户端由「模型管理」配置驱动）。 */
    @Bean
    public com.hiox.storage.vector.VectorFaqStore vectorFaqStore(
            VectorSettings vector, MilvusSettings milvus,
            ObjectProvider<HikariDataSource> pgDataSource,
            com.hiox.storage.mysql.mapper.ModelConfigMapper modelConfigMapper,
            com.hiox.server.model.ReloadableEmbeddingClient embedding) {
        int dims = embeddingDims(modelConfigMapper);
        if (vector.isPgvector()) {
            log.info("[vector] FAQ 向量存储 = pgvector (dims={})", dims);
            return new com.hiox.storage.vector.pg.PgVectorStore(
                    pgDataSource.getObject(), dims, embedding);
        }
        if (milvus.configured()) {
            log.info("[vector] FAQ 向量存储 = milvus（向量客户端由「模型管理」配置驱动）");
        }
        return new MilvusFaqStore(milvus.getHost(), milvus.getPort(), milvus.getUsername(),
                milvus.getPassword(), dims, embedding);
    }

    /** KB 知识块向量镜像：MySQL 摄取事务提交后同步分块向量（向量客户端可后台热替换）。 */
    @Bean
    public com.hiox.storage.vector.VectorKbChunkStore vectorKbChunkStore(
            VectorSettings vector, MilvusSettings milvus,
            ObjectProvider<HikariDataSource> pgDataSource,
            com.hiox.storage.mysql.mapper.ModelConfigMapper modelConfigMapper,
            com.hiox.server.model.ReloadableEmbeddingClient embedding) {
        int dims = embeddingDims(modelConfigMapper);
        if (vector.isPgvector()) {
            return new com.hiox.storage.vector.pg.PgVectorStore(
                    pgDataSource.getObject(), dims, embedding);
        }
        return new MilvusKbChunkStore(milvus.getHost(), milvus.getPort(), milvus.getUsername(),
                milvus.getPassword(), dims, embedding, milvus.getKbCollection());
    }

    /** Wiki 百科向量镜像：页面生成/编辑后同步，供 Wiki 语义检索路。 */
    @Bean
    public com.hiox.storage.vector.VectorWikiStore vectorWikiStore(
            VectorSettings vector, MilvusSettings milvus,
            ObjectProvider<HikariDataSource> pgDataSource,
            com.hiox.storage.mysql.mapper.ModelConfigMapper modelConfigMapper,
            com.hiox.server.model.ReloadableEmbeddingClient embedding) {
        int dims = embeddingDims(modelConfigMapper);
        if (vector.isPgvector()) {
            return new com.hiox.storage.vector.pg.PgVectorStore(
                    pgDataSource.getObject(), dims, embedding);
        }
        return new com.hiox.storage.milvus.KbWikiMilvusStore(milvus.getHost(), milvus.getPort(),
                milvus.getUsername(), milvus.getPassword(), dims, embedding);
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
                                 ObjectProvider<com.hiox.storage.vector.VectorKbChunkStore> kbVectorStore,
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
     * 可热替换的对话模型客户端。对话模型仅来自「模型管理」的大语言模型（CHAT）：
     * 启用配置按 priority 升序构成 FailoverChain——请求按优先级链发起，
     * 成员异常（未产出内容前）自动降级到下一优先级模型，逐成员独立熔断。
     * 后台保存/启停后由 ModelConfigService 热重建并原子替换本客户端。
     */
    @Bean
    public com.hiox.server.model.ReloadableChatModelClient chatModelClient(
            ExtensionRegistry registry,
            com.hiox.storage.mysql.mapper.ModelConfigMapper modelConfigMapper,
            @Value("${hiox.dev.fake-model:true}") boolean fakeEnabled) {
        return new com.hiox.server.model.ReloadableChatModelClient(
                initialChatClient(registry, modelConfigMapper, fakeEnabled));
    }

    /** 启动时从「模型管理」加载启用的大语言模型成链；DB 异常/无可用成员时回退 fake 演示模型。 */
    private ChatModelClient initialChatClient(ExtensionRegistry registry,
                                              com.hiox.storage.mysql.mapper.ModelConfigMapper mapper,
                                              boolean fakeEnabled) {
        try {
            var props = mapper.selectByType("CHAT").stream()
                    .filter(c -> c.getEnabled() != null && c.getEnabled())
                    .map(com.hiox.server.service.console.impl.ModelConfigServiceImpl::toProps)
                    .toList();
            if (!props.isEmpty()) {
                FailoverChain chain = ProviderFactory.buildChain(props);
                registry.registerExplicit(chain, ChatModelClient.class, 10, "*", "model.failover-chain");
                log.info("[harness] 对话模型兜底链就绪（模型管理·大语言模型）: {}",
                        chain.members().stream().map(FailoverChain.Member::name).toList());
                return chain;
            }
            log.info("[harness] 模型管理无启用的大语言模型");
        } catch (IllegalArgumentException e) {
            log.warn("[harness] 模型管理的对话模型均不可用: {}", e.getMessage());
        } catch (Exception dbDown) {
            log.warn("[harness] 启动加载模型管理配置失败，暂用演示模型: {}", dbDown.toString());
        }
        return fakeChatClient(registry, fakeEnabled);
    }

    private ChatModelClient fakeChatClient(ExtensionRegistry registry, boolean fakeEnabled) {
        if (!fakeEnabled) {
            throw new IllegalStateException("模型管理中没有可用的大语言模型，且 hiox.dev.fake-model=false");
        }
        var fake = new FakeStreamingChatClient();
        registry.registerExplicit(fake, ChatModelClient.class, 50, "*", "dev.fake-model");
        log.warn("[harness] 使用内置演示模型 FakeStreamingChatClient");
        return fake;
    }

    // ---------- 工具 ----------

    /** 检索融合器（EvidencePrefetch 与 knowledge_search 工具共用）：RRF + 可选 Rerank 精排。 */
    @Bean
    public com.hiox.agent.retrieve.HybridFusion hybridFusion(
            com.hiox.server.model.ReloadableRerankClient rerankClient,
            @Value("${hiox.rag.fusion-k:60}") int fusionK,
            @Value("${hiox.rag.rerank-candidates:24}") int rerankCandidates,
            @Value("${hiox.rag.rerank-threshold:0.30}") double rerankThreshold,
            @Value("${hiox.rag.fusion-min-raw-score:0.45}") double fusionMinRawScore) {
        return new com.hiox.agent.retrieve.HybridFusion(rerankClient, fusionK,
                rerankCandidates, rerankThreshold, fusionMinRawScore);
    }

    @Bean
    public ToolRegistry toolRegistry(ExtensionRegistry registry,
                                     ProductRepository productRepo,
                                     com.hiox.agent.skill.SkillRegistry skills,
                                     com.hiox.agent.retrieve.HybridFusion hybridFusion) {
        SearchEngineProvider tavily = new TavilySearchEngine();
        SearchEngineProvider zhiPu = new ZhiPuWebSearchEngine();

        safelyRegister(registry, new KnowledgeSearchTool(registry, hybridFusion));
//        safelyRegister(registry, new ProductCatalogTool(productRepo));
        safelyRegister(registry, tavily);
        safelyRegister(registry, zhiPu);
        safelyRegister(registry, new AskClarifyTool());
        // 一期不接工单系统：create_ticket 停用，无法解决时引导服务热线（二期恢复注册即可）
        // safelyRegister(registry, new CreateTicketTool());
        safelyRegister(registry, new AuditToolHook());

        var tools = new ToolRegistry();
        for (Tool t : registry.all(Tool.class)) {
            tools.register((com.hiox.agent.tool.AgentTool) t);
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
                                     ExtensionRegistry registry,
                                     com.hiox.agent.context.archive.ContextArchive contextArchive) {
        var llm = new LlmTitleGenerator(modelChain);
        var truncate = new TruncateTitleGenerator();
        safelyRegister(registry, llm);
        safelyRegister(registry, truncate);
        log.info("[harness] 标题生成: {} → {}（失败/熔断滑落）", llm.name(), truncate.name());
        return new com.hiox.server.service.impl.TitleServiceImpl(sessions, List.of(llm, truncate), contextArchive);
    }

    // ---------- 可观测性（Step/Span 追踪） ----------

    /**
     * Span 落库出口：MySQL 模式写 chat_turn_span（Turn 收尾整树批量插入）；
     * 非 MySQL（内存/演示）模式 NOOP——追踪为旁路能力，不阻塞任何主链路。
     */
    @Bean
    public com.hiox.agent.trace.SpanSink spanSink(
            ObjectProvider<MySqlDatabase> db,
            com.hiox.storage.mysql.mapper.TurnSpanMapper turnSpanMapper) {
        if (db.getIfAvailable() != null) {
            log.info("[trace] Step/Span 追踪落库：MySQL chat_turn_span");
            return new com.hiox.storage.mysql.MySqlSpanSink(turnSpanMapper);
        }
        return com.hiox.agent.trace.SpanSink.NOOP;
    }

    // ---------- 引擎（含混合检索注册） ----------

    @Bean
    public TurnEngine turnEngine(SessionRepository sessions, EventChannel channel,
                                 ChatModelClient modelChain, ToolRegistry tools,
                                 ExtensionRegistry registry,
                                 com.hiox.storage.vector.VectorFaqStore faqStore,
                                 com.hiox.storage.vector.VectorKbChunkStore kbChunkVectorStore,
                                 com.hiox.storage.vector.VectorWikiStore wikiVectorStore,
                                 com.hiox.storage.graph.Neo4jGraphStore neo4jGraphStore,
                                 GraphSettings graphSettings,
                                 ObjectProvider<MySqlDatabase> mysql,
                                 com.hiox.storage.mysql.mapper.KbChunkMapper kbChunkMapper,
                                 com.hiox.storage.mysql.mapper.ConsoleQueryMapper consoleQueryMapper,
                                 com.hiox.storage.mysql.mapper.KbWikiPageMapper kbWikiPageMapper,
                                 com.hiox.agent.skill.SkillRegistry skills,
                                 com.hiox.agent.trace.SpanSink spanSink,
                                 com.hiox.agent.context.ContextManager contextManager,
                                 com.hiox.server.model.EmbeddingManager embeddingManager,
                                 com.hiox.agent.retrieve.HybridFusion hybridFusion,
                                 @Value("${hiox.turn.max-model-rounds:8}") int maxRounds,
                                 @Value("${hiox.turn.wall-clock-seconds:180}") long wallClockSec,
                                 @Value("${hiox.turn.first-token-timeout-seconds:8}") long firstTokSec,
                                 @Value("${hiox.turn.input-token-budget:24000}") int inputBudget,
                                 @Value("${hiox.rag.prefetch-top-n:5}") int ragTopN,
                                 @Value("${hiox.rag.prefetch-budget-ms:1500}") long ragBudgetMs,
                                 @Value("${hiox.rag.bm25-refresh-seconds:60}") long bm25RefreshSeconds) {

        // 一期检索主力：Milvus FAQ 向量检索（Retriever 扩展点，优先级 20）
        if (faqStore.available()) {
            registry.registerExplicit(new com.hiox.storage.vector.VectorFaqRetriever(faqStore),
                    Retriever.class, 20, "*", "rag.vector-faq");
            log.info("[harness] FAQ 向量检索器已注册（{}）", faqStore.type());
        }

        // KB 分块语义检索：Milvus kb_knowledge（优先级 25，介于 FAQ 问答与关键词之间）
        if (kbChunkVectorStore.available()) {
            // 启用库过滤 + 按库向量模型分组：禁用库文档不召回，分模型各搜一次再合并
            MySqlDatabase kbDb = mysql.getIfAvailable();
            registry.registerExplicit(
                    new com.hiox.storage.vector.VectorKbChunkRetriever(kbChunkVectorStore,
                            kbDb == null ? null : () -> kbDb.enabledLibraryDocIdsByEmbedModel(),
                            name -> embeddingManager.forName(name)),
                    Retriever.class, 25, "*", "rag.vector-kb");
            log.info("[harness] KB 分块向量检索器已注册");
        }

        // BM25 词法检索（内存倒排索引，优先级 30）：idf 加权绝对分替代 FULLTEXT 归一分，
        // 索引后台构建 + TTL 惰性重建，库开关走查询期过滤
        MySqlDatabase database = mysql.getIfAvailable();
        if (database != null) {
            registry.registerExplicit(
                    new com.hiox.storage.mysql.Bm25ChunkRetriever(database, bm25RefreshSeconds, 0.35d),
                    Retriever.class, 30, "*", "rag.bm25");
            log.info("[harness] BM25 词法检索器已注册（刷新周期 {}s）", bm25RefreshSeconds);

            // Wiki 百科语义检索（kb_wiki 集合，优先级 23）：库开关实时过滤；
            // 命中词条沿互链一跳扩展（衰减分），聚合散落在相关词条中的知识
            if (wikiVectorStore.available()) {
                registry.registerExplicit(
                        new com.hiox.storage.vector.VectorWikiRetriever(wikiVectorStore,
                                consoleQueryMapper::selectWikiEnabledLibraries,
                                kbWikiPageMapper),
                        Retriever.class, 23, "*", "rag.vector-wiki");
                log.info("[harness] Wiki 向量检索器已注册（含互链扩展）");
            }

            // 知识图谱检索（实体一跳邻居补充召回，优先级 24）：总开关 + Neo4j 健康双门槛
            if (graphSettings.isEnabled() && neo4jGraphStore.available()) {
                registry.registerExplicit(
                        new com.hiox.storage.graph.KbGraphRetriever(neo4jGraphStore, kbChunkMapper,
                                consoleQueryMapper::selectGraphEnabledLibraries),
                        Retriever.class, 24, "*", "rag.kb-graph");
                log.info("[harness] 知识图谱检索器已注册");
            } else {
                log.info("[harness] 知识图谱检索未启用（hiox.graph.enabled=false 或 Neo4j 不可达）");
            }
        }

        PreprocessPipeline pipeline = new PreprocessPipeline(List.of(
                new NormalizeStep(),
                new SensitiveFilterStep(),
                new SlotCoreferenceRewriteStep(),
                new RuleRouteStep(),
                new EvidencePrefetchStep(registry, ragTopN, Duration.ofMillis(ragBudgetMs),
                        hybridFusion)));

        var policies = new TurnEngine.Policies(maxRounds,
                Duration.ofSeconds(wallClockSec), Duration.ofSeconds(firstTokSec), inputBudget);
        return new TurnEngine(sessions, channel, modelChain, tools,
                new SandboxedToolExecutor(tools), pipeline, registry, policies, skills, spanSink, contextManager);
    }
}
