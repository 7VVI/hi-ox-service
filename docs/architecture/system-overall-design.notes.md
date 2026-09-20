# 完整整体设计图 · 配套说明（沟通计划 + 阅读笔记 + 交付摘要）

事实源为代码（as-built）；本 HTML 是**派生沟通产物**，改代码后应重生成，勿手改 SVG 文案与代码脱节。
深度视图「上下文与工作记忆治理」单独成页：`context-governance.html`（同目录），本页第⑥节交叉引用。

## 沟通计划
- **受众 / 决策**：后端·架构·值班运维。需要据此判断“链路是否完整、能力边界在哪、从哪扩展、哪里是坑”。
- **消息层次**：先给分层全景（系统是什么）→ 端到端回合流（一次请求怎么走）→ 四个子系统展开（前置/检索/知识库构建/网关）→ 扩展点与稳定性 → **落差清单**。
- **刻意隐藏**：每个 provider 协议的字段级差异、admin-ui 具体页面、单条 SQL——按需再下钻，不塞进总图。
- **视图状态**：全部为现状视图；未落地能力一律不画成正常路径，改列第⑨节。

## 阅读顺序
- 新人：①全景 → ②回合流 → ⑧扩展点。
- 排障/值班：②（红线：超限恢复 / 路由短路）→ ⑦网关决策 → ⑨落差。
- 评审：⑨落差表优先 + ④检索量纲风险 + ⑤异步链的软依赖与无分布式锁。

## 每张图回答的问题
1. 分层全景：各模块归属与依赖方向（含降级/可选虚线）。
2. 端到端回合流：一次输入的完整生命周期，及“每个模型请求前必过治理关口”。
3. 前置治理与路由：五步真实语义 + 路由只有 AGENT/HUMAN_FASTPATH（澄清走工具）。
4. 检索融合：五路召回 + **两条独立融合路径**（预取 vs knowledge_search 工具）+ 存储分工。
5. 知识库构建：三段异步 Worker 状态机，图谱先于 Wiki 的强先后约束。
7. 模型网关：FailoverChain 逐成员熔断与按 `ProviderFailure.Kind` 的转移规则。

## 关键“落差”（务必与代码对齐，勿按常识理解）
- 敏感词=硬编码词表仅掩码，**非审核闸门**；`attrs.sensitiveHits` 写而不读。
- `RouterDecision` 无 CLARIFY；规则澄清路径休眠，真实澄清来自 `ask_clarify` 工具。
- `transfer_human` 类未注册 → 模型侧不可见（引擎按名特判）。
- FAQ 事实源是 **Milvus**（无 MySQL 表）；Wiki/Graph 检索以 `database!=null` 为前置。
- 关键词路分数为 max 归一相对分，与余弦绝对分**量纲不同质**（融合偏置风险，推断）。
- 摄取/图谱/Wiki Worker **无分布式锁**，仅单实例 AtomicBoolean + 启动 PROCESSING 恢复（多副本有风险，推断）。
- 会话主键实为 `Ids.id("conv")` 字符串，仅 `kb_chunk` 走 Leaf（与“一律 Leaf”表述有出入）。
- `RerankClient` 无实现；VLM 未确认接入主链路；外置存储默认仅本地单实例。

## 证据锚点（节选，完整见各图脚注与页脚）
- 回合流/短路：`TurnEngine.prepareTurn:206-252`、`callModel:348-366`、`cannedHumanHandoff/returnWithClarify:502-517`
- 前置五步：`pipeline/steps/{NormalizeStep,SensitiveFilterStep,SlotCoreferenceRewriteStep,RuleRouteStep,EvidencePrefetchStep}.java`
- 检索五路 + 融合：`HarnessConfig.turnEngine():662-715`、`retrieve/Retriever.java`、各 `*Retriever`、`KnowledgeSearchTool.java`
- 知识库构建：`KbIngestWorker` / `GraphExtractWorker` / `WikiGenerateWorker`、`GraphWikiDbMigrator:31-63`、`Neo4jGraphStore.mergeGraph`
- 网关：`FailoverChain.java`、`ProviderFailure.java`、`ReloadableChatModelClient`、`AbstractSseChatClient`
- 持久化/事件：`ConversationServiceImpl`、`EventChannel`、`schema.sql`（conversation/history/rollout/span）

## 置信度约定
`high`=代码直读；`med`=多信号推断（如量纲偏置、多副本风险）；`low/未确认`=VLM 接入点等。落差表逐行标注。

## 维护提示
新增一路检索/一个工具/一个 Worker：分别落到第④/⑧/⑤节的对应行与表；若属“未接/休眠”，进第⑨节而非画进主流程。
