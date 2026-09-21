# AGENTS.md — hi-ox-service

海鸥测绘 AI 客服后端：Spring Boot 3.3 多模块 Maven 项目 + **自研 Agent Harness**（禁用 Spring AI / LangChain4j 等 Agent 框架）。JDK 21（全局虚拟线程）。

## 模块与职责（依赖自上而下）

| 模块 | 职责 |
|---|---|
| hiox-common | Result/Json/异常/ErrorCode、SPI 注解 `@Capability`、Leaf 发号器工具 |
| hiox-agent-core | Agent 循环（TurnEngine/ToolEngine）、EventChannel、Retriever 扩展点、Tool/Skill 内核 |
| hiox-model-gateway | LLM/Embedding/Rerank SPI + 三协议实现（OpenAI 兼容/Anthropic Messages/Responses）+ FailoverChain |
| hiox-rag | 文档解析（Tika/OCR）、切片、FAQ 解析、ChunkStore 端口 |
| hiox-tools | 具体 Agent 工具（knowledge_search 等，`@Capability` 注册） |
| hiox-media | ASR（智谱/echo mock） |
| hiox-storage | MySQL（事实源）、Milvus（向量）、OSS、Neo4j（图谱）、Retriever 实现 |
| hiox-server | 总装配（HarnessConfig）、SSE API、管理后台 API、admin-ui 前端 |

## 常用命令

```bash
mvn -q compile -DskipTests            # 全量编译
mvn -q test -Dtest='!ServerSmokeTest' # 全量测试（ServerSmokeTest 依赖真实大模型，见“坑”）
mvn -q install -pl hiox-storage -DskipTests   # 改动底层模块后必须 install，否则 -pl 构建用本地仓库旧构件
mvn spring-boot:run -pl hiox-server -Dspring-boot.run.arguments=--server.port=8089  # 测试实例
```

管理后台前端在 `hiox-server/admin-ui`（Vue3+TS+Vite+Tailwind4+echarts，产物输出到 `hiox-server/src/main/resources/static/admin`，固定文件名）：

```bash
npm run type-check   # vue-tsc
npm run build        # 构建产物进 Spring Boot static
npm run dev          # dev 5175，代理 /admin/api 到 8088
```

## 架构边界（改代码前必读）

- **总装配在 `hiox-server/config/HarnessConfig`**：数据源、模型链（模型管理表驱动 FailoverChain）、Retriever/工具注册（`registry.registerExplicit`）、`store.mode`/`oss.mode` 分支都在这里。
- **存储分工**：MySQL 是业务事实源；向量存储可切 milvus（默认）/pgvector（hiox.vector.type），三者集合/表（kb_knowledge/faq_knowledge/kb_wiki）可随时重建，FAQ 事实源只在向量存储里（切换后需重新导入）；Neo4j 只存图谱实体关系（`hiox.graph.enabled=false` 或连不上时全链路静默降级，绝不抛错到主链路）。
- **检索扩展点**：新检索路实现 `Retriever` SPI（失败必须返回空列表），在 `HarnessConfig.turnEngine()` 注册并给优先级（FAQ 20 / Wiki 23 / 图谱 24 / KB 向量 25 / BM25 30）；score 统一 0~1。
- **检索融合**：五路召回经 `HybridFusion`（hiox-agent-core，`@Bean` 共享给 EvidencePrefetch 与 knowledge_search 工具）做 RRF 融合 + Rerank 精排后才成为证据——重排模型在「模型管理」配置 Rerank 类型（未配置时退化为 RRF 排序 + ≥2 路共识/单路强分规则）；不要在各路 Retriever 内部私加跨路合并逻辑。
- **管理台登录**：sa-token（cookie 会话，`SaTokenConfigure` 拦 `/admin/api/**`，`/admin` 页面在 Controller 内校验重定向）；账号在 `sys_user` 表（AuthDbMigrator 幂等建表 + 内置 admin）；登录页 `templates/admin/login.html` 自包含。C 端 `/api/v1/**` 不鉴权（网关层职责）。
- **异步任务模式**：上传只建 PENDING 行，`@Scheduled` Worker 轮询处理（AtomicBoolean 防重入 + 重试≤3 + `@PostConstruct` 幂等 ALTER 迁移和 PROCESSING 恢复）。图谱抽取在 Wiki 生成之前完成（WikiGenerateWorker 会等 graph_status）。
- **表结构**：`hiox-storage/src/main/resources/db/schema.sql` 是全量 DDL；存量库升级用各 Worker/Migrator 里的幂等 ALTER（不要只改 schema.sql）。
- **主键**：一律 Leaf 号段发号（`LeafIdGenerator.nextId(bizTag)`），不用数据库自增。

## 代码约定

- **Service 一律接口 + impl 包**：接口在原包原名（注入方 import 不变），实现类 `XxxServiceImpl` 放同模块 `impl/` 子包（参考 `service/console`、`service/graph`）。Worker/Migrator/纯工具类不接口化。
- **禁止 Map 传参/返回**：Service 接口与 Controller 接口的方法签名一律禁止 `Map<String, Object>`——请求/响应必须定义具体 VO（record，放 `com.hiox.server.api.vo`），**每个字段都要有注释**；返回结构复用已有 VO 的嵌套 record 即可（参考 `GraphOntologyVO`/`GraphEntityDetailVO`）。内部私有解析（如切片策略 JSON）不受限。
- **无崩溃原则**：检索/后台任务失败只记日志降级或重试，绝不让异常穿透到聊天主链路。
- **MyBatis**：SQL 全部在 `resources/mapper/*.xml`；VO 是 record 且开启 `arg-name-based-constructor-auto-mapping`——结果集必须用别名覆盖 record 全部分量（缺列用 `CAST(NULL ...)` 补齐）。
- **LLM 一次性调用**：复用 `service/support/LlmOnce`（流式聚合 + thinking disabled），输出 JSON 必须容错解析（剥围栏/截括号/失败重试一次）。
- **日志**：slf4j，中文业务日志带 `[模块]` 前缀（如 `[graph-extract]`）。

## 已知的坑

- **ServerSmokeTest** 调真实大模型断言澄清/卡片，天然波动常失败——基线也失败，勿当回归。
- **`mvn -pl hiox-server` 不带 `-am` 时**用本地仓库旧构件：改了底层模块先 `install` 该模块。
- **Git Bash curl 发中文 JSON 会变 GBK** 导致服务端 UTF-8 解析失败：把 body 写成 UTF-8 文件后 `--data-binary @file`。
- **admin-ui 产物文件名固定**（index.css/admin-app.js）：Thymeleaf 引用带 `?v=启动时间戳` 做缓存失效；改前端后需 `npm run build` 并重启后端才生效。
- **8088 通常是用户 IDEA 里跑的实例**——验证用 8089（`--server.port=8089`），不要动 8088。
- 外部依赖地址在 `application.yml`：MySQL/Redis 指向 43.138.216.65，Milvus 172.16.36.45，Neo4j 本地 docker（`docker compose --profile graph up -d neo4j`）。

## 文档

- `docs/architecture/AI智能客服全量架构设计.md` — 全量架构（事件协议 §14.2、检索链路、模块边界）
- `docs/Milvus_FAQ知识库完整方案设计.md` — FAQ/KB 检索链路设计
- 知识图谱 + Wiki 参考 WeKnora（GraphRAG + taxonomy 概念树 + 互链百科），本体在 `kb_library.ontology`，概念归类在 WikiGenerateService 概念聚类步骤。
