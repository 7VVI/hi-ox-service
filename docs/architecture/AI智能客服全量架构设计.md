# 测绘行业 AI 智能客服系统（hi-agent）全量架构设计

> 版本：v1.0（2026-08-27）
> 定位：面向测绘行业的售前咨询 / 技术支持 / 售后服务 AI 客服。
> 硬性约束：**不使用任何现有 AI 框架**（禁用 Spring AI / LangChain4j / Agents-Flex / Semantic Kernel 等），自研 Agent Harness，架构思想借鉴 `openai/codex` 与 `deepseek-ai/deepseek-harness`。
> 说明：Spring Boot 仅作为 Web/IoC/配置基座使用（不承载任何 AI 能力）；若要求更纯粹可替换为纯 JDK + `com.sun.net.httpserver`，本文的分层设计不受影响。

---

## 目录

1. [需求与能力清单](#1-需求与能力清单)
2. [借鉴要点映射：Codex 与 DeepSeek-Harness](#2-借鉴要点映射)
3. [总体架构](#3-总体架构)
4. [技术选型与依赖约束](#4-技术选型与依赖约束)
5. [工程结构（Maven 多模块）](#5-工程结构)
6. [自研 Harness 详细设计](#6-自研-harness-详细设计) ← 核心章节
7. [模型网关层](#7-模型网关层)
8. [工具层（Tool System）](#8-工具层-tool-system)
9. [RAG 子系统](#9-rag-子系统)
10. [语音链路（ASR）](#10-语音链路asr)
11. [识图链路（VLM）](#11-识图链路vlm)
12. [富媒体推送协议](#12-富媒体推送协议)
13. [指代消解与澄清引导](#13-指代消解与澄清引导)
14. [接口设计（API 协议）](#14-接口设计api-协议)
15. [数据模型](#15-数据模型)
16. [高可用与容灾设计（FMEA）](#16-高可用与容灾设计fmea)
17. [安全合规](#17-安全合规)
18. [可观测性与评测体系](#18-可观测性与评测体系)
19. [关键代码骨架](#19-关键代码骨架)
20. [实施路线图](#20-实施路线图)

---

## 1. 需求与能力清单

| # | 业务需求 | 架构落点 |
|---|---------|---------|
| R1 | 产品咨询 → 直接推送产品图片 / 产品链接 | 工具 `product_catalog` + 结构化附件协议（PRODUCT_CARD） |
| R2 | 技术问题 → 推送文档下载 | 工具 `document_delivery` + 附件协议（DOCUMENT），防幻觉白名单 |
| R3 | 常见问题 → RAG 问答 | 知识库 + 混合检索 + 重排 + 引用溯源 |
| R4 | 联网搜索 | `web_search` 工具 + 多供应商 SPI（博查/Serper/Tavily/Bing…） |
| R5 | 识图 | VLM 多模态消息 + 独立图像理解工具（OCR 兜底） |
| R6 | 兜底模型 | 模型网关 FailoverChain + 熔断降级 |
| R7 | 语音识别 | ASR Provider SPI（非实时上传 + WebSocket 实时流式） |
| R8 | 可扩展（如联网搜索接入多家） | 一切皆插件的 ExtensionPoint 内核（借鉴 deepseek-harness） |
| R9 | 高可用，不能因一点错误死机 | 全链路超时预算、隔离线程池、熔断、把错误转为 observation、无崩溃原则 |
| R10 | 指代消解 | 会话状态槽位记忆 + 小模型 QueryRewrite 前置步骤 |
| R11 | 含糊提问正确引导 | Clarify 循环：低置信度 → 结构化澄清卡片（选项按钮） |

---

## 2. 借鉴要点映射

### 2.1 来自 openai/codex（终端编码智能体，Rust）

| Codex 的做法 | 本项目的对应设计 |
|---|---|
| Agent 主循环：模型流式响应 ⇄ 工具执行，直到回合结束 | §6.3 Turn Loop 状态机（MODEL_STREAMING ⇄ TOOL_EXECUTING） |
| `.jsonl` rollout 文件：append-only 记录全部事件，可回放/续跑 | §6.5 RolloutStore（对象存储 append-only jsonl + 断线重放 Last-Event-ID） |
| `/compact` 上下文压缩：超阈值后用模型摘要旧历史 | §6.6 CompactPolicy（60% 触发摘要压缩，保留近 K 轮原文+关键槽位） |
| 流式中断检测、请求级 retry/backoff、provider 故障转移 | §7.4 失败分级与重试矩阵（流中断 < N token 判定失败并可恢复） |
| exec 工具带超时/沙箱/审批（approval policy） | §8.4 工具执行沙箱（超时、并发信号量、结果截断、高危操作确认） |
| 统一的 Protocol 类型（Op/Event 严格序列化） | §6.4 AgentEvent 事件协议（seq 单调递增，全部 JSON Schema 化） |
| 每回合有明确 Token/Cost 结算 | §6.3 turn.completed 携带 usage；turn 表落库成本核算 |

### 2.2 来自 deepseek-ai/deepseek-harness（"Everything is a Plugin"）

| DeepSeek Harness 的做法 | 本项目的对应设计 |
|---|---|
| 内核极小，一切能力皆为插件（apps/packages/plugins 分层） | §6.7 HarnessKernel：核心只有 Loop + Session + EventChannel，其余全是 Plugin |
| 基于 Cordis 的容器化扩展点（声明能力 → 注入到 ExtensionPoint） | §6.7 自研轻量 ExtensionPoint 注册表（@Capability 注解 + priority + 运行时启停） |
| Context 分层作用域（全局/channel/会话独立上下文） | §6.2 Scope 设计：GLOBAL 渠道配置 ↔ SESSION 会话状态隔离 |
| 插件间通过事件总线解耦 | §6.4 同一条 AgentEvent 总线同时服务「前端推送」「持久化」「trace」三个消费者 |
| Web UI 由 harness 同源提供 | §14 server 模块同仓提供 REST/SSE/WS 与运营后台 API |

> 结论：**Codex 给我们"回合循环工程化"的范式，DeepSeek-Harness 给我们"内核最小化 + 一切皆插件"的组织范式。**

---

## 3. 总体架构

```
┌───────────────────────────────────────────────────────────────────────────┐
│  接入层   Web 嵌入组件 / APP / 微信公众号(未来)                              │
│          REST(SSE 流式问答) · WebSocket(实时语音) · 上传(图片/音频)            │
├───────────────────────────────────────────────────────────────────────────┤
│  应用层 (hiox-server)                                                      │
│  ConversationController · AsrGateway · UploadService · AdminOps(KB运营)     │
├───────────────────────────────────────────────────────────────────────────┤
│  ┌───────────────────── 自研 Agent Harness (hiox-agent-core) ───────────┐  │
│  │  PreprocessPipeline        TurnLoop 状态机           EventChannel     │  │
│  │  ASR→审核→指代消解→路由    MODEL⇄TOOL 循环           seq事件总线        │  │
│  │  SessionState(Slot记忆)    CompactPolicy             RolloutStore      │  │
│  │  ToolRegistry              ClarifyLoop               Watchdog          │  │
│  └──────┬──────────────────────┬───────────────────────┬───────────────┘  │
├─────────┼──────────────────────┼───────────────────────┼──────────────────┤
│  能力层  │ hiox-model-gateway    │ hiox-tools            │ hiox-media       │
│         │ ChatModel SPI         │ web_search(SearchEngine│ AsrProvider SPI  │
│         │ Embedding/VLM SPI     │  Provider SPI×N家)     │ 讯飞/阿里/本地     │
│         │ OpenAI兼容协议实现      │ product_catalog        │ VlmAnalyzer      │
│         │ FailoverChain+熔断     │ knowledge_search       │ ImageUnderstanding│
│         │                       │ document_delivery ...                     │
├─────────┼──────────────────────┴───────────────────────┴──────────────────┤
│  数据层  │ hiox-rag: Ingestion(Tika/OCR→Chunk→Embed→Index)                 │
│         │           HybridRetrieval(pgvector HNSW + BM25 → Rerank)         │
│         │ PostgreSQL(+pgvector/全文索引) · Redis(会话锁/热缓存)              │
│         │ MinIO/OSS(文档·图片·音频·rollout归档) · 可选 Kafka(削峰/审计)       │
├───────────────────────────────────────────────────────────────────────────┤
│  支撑面  Prometheus/Micrometer 指标 · SkyWalking/OpenTelemetry Trace       │
│          ELK 日志 · 黄金问答集离线评估 · Grafana 告警                        │
└───────────────────────────────────────────────────────────────────────────┘
```

一次典型回合的数据流：

```
用户语音提问 ──► ASR转写 ──► 输入审核 ──► 指代消解改写(小模型,800ms预算)
   ──► 意图路由 ──► [预取]知识检索/产品检索/联网搜索结果作为候选证据
   ──► 组装上下文(system prompt + 压缩后的历史 + 证据 + 工具清单)
   ──► TurnLoop: 主模型流式生成 ⇄ 工具调用(knowledge_search/product_catalog/web_search...)
   ──► 回答文本(含 [kb:docId] 引用标记与资源占位符【产品:P102】【文档:D55】)
   ──► 服务端白名单校验并把占位符渲染为 PRODUCT_CARD / DOCUMENT / LINK 附件
   ──► SSE 逐 token 推流给前端 + 落库 + rollout 归档 + 用量计费
```

---

## 4. 技术选型与依赖约束

| 维度 | 选型 | 理由 / 备注 |
|---|---|---|
| 语言 | JDK 21 (LTS)，启用虚拟线程 | 工具 IO 密集，虚拟线程显著降低阻塞成本 |
| 基座框架 | Spring Boot 3.x（仅 web/validation/actuator/config） | **任何 spring-ai / langchain4j 依赖一律禁止** |
| HTTP 客户端 | java.net.http.HttpClient（模型 SSE 手写解析）+ OkHttp（部分三方 SDK 场景） | 模型流式协议自己实现，可控可测 |
| 序列化 | Jackson（含 JsonNode 用于工具参数校验） | — |
| 缓存/锁 | Redisson（分布式锁、限流器） | 同会话并发回合互斥锁 |
| 存储 | PostgreSQL 15 + pgvector + tsvector 全文检索 | 一个库同时满足向量、BM25-like、业务表；P1 可选升级 ES8 |
| 对象存储 | MinIO（私有化）/ 云 OSS（SaaS） | 文档原图、音频、rollout 归档 |
| 异步总线 | 进程内 EventChannel（自研，Disruptor 可选优化） | 不引入 MQ 也能跑；Kafka 仅在审计削峰需求出现后接入 |
| 监控 | Micrometer + Prometheus + SkyWalking agent | 零侵入 trace |
| 文档解析 | Apache Tika + PaddleOCR（HTTP 服务形态，非 Java 内嵌训练） | PDF/Word/扫描件 |
| ASR | 讯飞实时听写 WS / 阿里 Paraformer / 本地 FunASR | SPI 多实现，按部署环境选择 |

**依赖纪律**：`hiox-agent-core`、`hiox-model-gateway` 两个模块只允许依赖 JDK/Jackson/SLF4J —— 保证 harness 与模型层可以在任何宿主里复用（单测零 Spring 启动）。

---

## 5. 工程结构

```
hi-ox-service/
├── pom.xml                          # parent：统一版本/BOM/编译参数
├── docs/architecture/               # 本文
├── hiox-common/                     # 错误码、Result、ID生成、时间、JSON工具
├── hiox-agent-core/                 # ★自研Harness（无Spring依赖）
│   └── com.hiox.agent.kernel        #   Kernel/Plugin/ExtensionPoint 注册表
│       .loop                        #   TurnLoop/StateMachine/Watchdog
│       .session                     #   SessionState/SlotMemory/SessionRepo
│       .event                       #   AgentEvent/EventChannel/seq管理
│       .context                     #   ContextWindow/CompactPolicy/TokenEstimator
│       .rollout                     #   RolloutWriter/RolloutReplayer(jsonl)
│       .pipeline                    #   PreprocessStep SPI(input pipeline)
│       .tool                        #   ToolRegistry/ToolExecutor/沙箱策略
├── hiox-model-gateway/              # ★模型抽象与多厂商（无Spring依赖）
│   └── com.hiox.model.chat          #   ChatModelClient SPI / ChatRequest / ModelEvent(SSE解析)
│       .provider.openaicompat       #   通义/DeepSeek/Kimi/智谱/OpenAI 共用实现
│       .failover                    #   FailoverChain/CircuitBreaker/RetryPolicy
│       .embed / .vlm                #   EmbeddingClient / VlmClient SPI
├── hiox-tools/                      # 内置工具集
│   └── websearch/                   #   SearchEngineProvider SPI + bocha/serper/tavily/bing 实现
│       product/  docs/  kb/  ticket/ media/ clarify/
├── hiox-rag/                        # 摄取管线 + 检索
│   ├── ingest  (parse/chunk/embed/index, 支持定时增量与手动触发)
│   └── retrieve(HybridRetriever/RerankClient/CitationBuilder)
├── hiox-media/                      # asr(Provider SPI + 讯飞/阿里/funasr实现)、audio、image
├── hiox-server/                     # Spring Boot 装配与对外接口
│   ├── api/   (ConversationController[SSE]/UploadController/AsrWsHandler/AdminKbController)
│   ├── plugin/（各实现以 @Bean/@Capability 暴露进 Kernel）
│   ├── persist/(MyBatis-JPA 自选，仓储实现)
│   └── resiliency/（顶层兜底拦截、静态降级话术）
└── hiox-eval/（可选）                # 黄金问答集回归评测 CLI
```

构建纪律：parent 统一 `-parameters -Xlint`；`hiox-agent-core/model-gateway/tools/rag/media` 产出的所有公共行为必须有脱离网络的单测（Mock provider）。

---

## 6. 自研 Harness 详细设计（核心章节）

### 6.1 领域模型

```java
Conversation(id, userId, channel, status, summary, slotMemory, createdAt)
Turn(id, conversationId, seq, userRef, state, modelUsed, degraded, usageTokens, costFen, latencyMs)
Message(turnId, role∈{user,assistant,tool,system}, content(Markdown), attachments[], citations[], audioUrl?)
ToolCall(id, turnId, name, argsJson, resultDigest, status, durationMs, error?)
```

- `Turn` 是计费/限流/追踪的最小单位；一回合内可有多次模型调用。
- `attachments[]` 见 §12 富媒体协议；`citations[]` 见 §9.4 引用溯源。

### 6.2 会话与作用域

```java
final class SessionState {
    String sessionId;
    SlotMemory slots;                    // 已确认实体：当前产品SKU、文档id、用户地区、坐标系等
    Deque<TurnSnapshot> recentTurns;     // 近 K 轮原文
    String rollingSummary;               // compact 后的历史摘要（持续滚动更新）
    long seq;                            // 全局事件序号，用于 SSE 续传
}
```

`SlotMemory` 是指代消解的第一手段：每当工具返回产品/文档并获用户确认（"就这个型号"），则写入槽位：
`{lastProduct: {sku:"HT-2000", name:"航测无人机 HT-2000"}, lastDoc:{...}}`，并在每轮组装 system prompt 时注入"已确认上下文"。轮内的代词首先由槽位解释，解释不了才走小模型改写。

### 6.3 TurnLoop 状态机

```
RECEIVED
  → PREPROCESSING     (ASR文本补齐/输入审核/PII脱敏)
  → REWRITING         (指代消解，§13.1；失败=降级用原句，绝不阻断)
  → ROUTING           (意图分类：FAQ快答通道 / 正常agent / 纯闲聊安抚 / 转人工)
  → RETRIEVING        (可选预取：并行发起 kb + 产品 + 联网搜索候选证据，300~1500ms 预算)
  → CLARIFYING?       (置信度不足→发澄清卡片→挂起 WAITING_USER_INPUT)
  → MODEL_STREAMING ⇄ TOOL_EXECUTING      (最多 maxSteps=8 次模型往返)
  → FINALIZING        (占位符→附件渲染校验；引用核对；输出审核)
  → DONE | DEGRADED | FAILED
```

守护约束（硬编码防御，任何一个被触发都转入正常收尾而不是异常抛出）：

| 守护项 | 默认值 | 触发动作 |
|---|---|---|
| turn 总时限 Watchdog | 180s | 截止当前流，产出 DEGRADED 事件与安抚话术，落盘已生成的部分 |
| 单次模型调用超时 | 首包 8s / 整体 60s | 走 §7.4 失败转移 |
| 工具调用步数上限 | 8 步模型往返 / 12 次工具 | 强制总结作答 |
| 工具结果体积 | 4000 字符截断 | 注明 `[结果过长已截断]` |
| Token 预算 | 输入 ≤ 模型窗口 ×0.6 | 先裁剪证据→再触发 compact |

**无崩溃原则**：TurnLoop 最外层 catch-all。任何层级异常都被翻译成结构化的 `AgentEvent.Degraded(code, userTip)` 或 `ToolError observation` 回灌给模型继续对话——组件可以失败，回合必须闭环。

### 6.4 事件流协议（EventChannel）

所有内部动作用统一的 `AgentEvent`（Jackson 多态，`type` 判别字段）表达，`seq` 在会话内单调递增：

```java
sealed interface AgentEvent permits
  TurnStarted, DeltaText, DeltaReasoning,        // 模型token/思维链增量
  ToolStarted, ToolFinished, ToolFailed,         // 工具生命周期
  AttachmentPushed,                              // PRODUCT_CARD/DOCUMENT/LINK 富媒体
  CitationListed,                                // 知识引用列表
  ClarifyRequested,                              // 澄清问题+选项
  UsageReported, TurnCompleted, TurnDegraded, TurnFailed;
```

同一事件流有三个互不影响的消费者（copy-on-dispatch，单个订阅者异常不影响其他）：

1. **前端出口**：SSE `data:` 帧（见 §14.2）；
2. **RolloutWriter**：append-only jsonl 持久化；
3. **TraceExporter**：打点上报。

客户端断线后凭 `Last-Event-ID=seq` 从 RolloutStore 重放缺口事件——这是从 codex "rollout 可回放"直接借来的可用性设计。

### 6.5 Rollout 持久化（借鉴 codex）

- 写路径：`RolloutAppender.append(sessionId, event)` → 内存 buffer（AsyncAppender，批量 flush，≤50ms/32KB）→ 本地磁盘/MinIO 对象 `rollout/{sessionId}/{yyyyMMdd}.jsonl`。
- 读路径：`RolloutReplayer.replay(sessionId, afterSeq)` 支持断线续传与会话历史重建；DB 只存摘要与索引（首末 seq、大小、事件计数），正文在对象存储。
- 服务重启恢复：启动时扫描未闭合 rollout，将 in-flight turn 标记为 `interrupted`，并向在线客户端推 `TurnDegraded(RECOVERED_ASK_AGAIN)`——不允许出现"半句答案永远挂着"的状态。

### 6.6 上下文管理与压缩（借鉴 codex /compact）

```
ContextWindow 组装顺序:
[system_prompt(业务规则+人设+输出格式契约)]        ~1.5k tokens，常驻
[compact_summary(历史摘要)+ 已确认SlotMemory]     ≤1k
[近3轮完整对话]                                   动态
[本轮预取证据 top-N]                               ≤4k（去重合并后）
[当前轮新产生的 tool observations]                 动态，受上限
```

CompactPolicy：当估算输入 token > 窗口×0.6 时，用**廉价小模型**把"较老的轮次+冗长工具observation"压缩成事实清单式摘要（保留 SKU、工单号、错误码等实体），删除原文明细。压缩本身失败不阻断主流程（跳过本次压缩即可）。TokenEstimator 使用 `chars/1.8 + 中文修正系数` 的粗估，再以真实 usage 校准偏差。

### 6.7 插件内核（借鉴 deepseek-harness "Everything is a Plugin"）

内核只保留五件事：**TurnLoop、SessionRepo、EventChannel、RolloutStore、ExtensionRegistry**。其余能力全部是插件提供的 ExtensionPoint 扩展实现：

```java
public interface ExtensionPoint {}
public interface ChatModelClient extends ExtensionPoint {}        // 模型
public interface SearchEngineProvider extends ExtensionPoint {}   // 联网搜索(多家并存,权重编排)
public interface AsrProvider extends ExtensionPoint {}            // 语音识别
public interface Retriever extends ExtensionPoint {}              // RAG向量/关键词/混合
public interface PreprocessStep extends ExtensionPoint {}         // 前置处理管道(有序)
public interface Tool extends ExtensionPoint {}                   // 工具

@Retention(RUNTIME) @Target(TYPE)
public @interface Capability {
    Class<? extends ExtensionPoint> value();
    int priority() default 100;          // 数字小者优先
    String channel() default "*";        // 按渠道生效(web/wechat/*)
}

public final class ExtensionRegistry {
    <T extends ExtensionPoint> List<T> all(Class<T> ep, String channel); // 排序+过滤
    <T extends ExtensionPoint> Optional<T> first(Class<T> ep, String channel);
    void enable(String pluginId) / disable(String pluginId);             // 运行时启停(运维API)
}
```

- Spring 装配桥接：server 模块用 `BeanPostProcessor` 把带 `@Capability` 的 Bean 注册进 Registry（core 模块自身不依赖 Spring）。
- 新增一家联网搜索 = 新建一个类 + `@Capability(SearchEngineProvider.class, priority=50)` + 配置段 —— **对既有代码零修改**（OCP）。
- registry 支持 fail-fast 健康巡检：启动时逐一探测插件 `health()`，不健康者标记 disabled 并告警，而不是阻止启动。

### 6.8 前置处理管道 PreprocessPipeline

有序执行 `PreprocessStep`，任一步骤声明 `skipOnFailure=true` 则该步失败放行，否则转 DEGRADED 快速回复：

```
AudioTranscribeStep → SensitiveWordFilterStep(输入审核) → PiiMaskStep(手机号/身份证掩码留存)
→ CoreferenceRewriteStep(§13.1) → IntentRouteStep(RouterDecision)
```

IntentRoute 四路：
- `FAST_FAQ`：语义命中高置信 FAQ（cos ≥ 0.92 且 rerank 确认）→ 直接模板/小模型润色作答，省下主模型成本与延迟；
- `AGENT`：默认走 TurnLoop；
- `HUMAN`：用户情绪激烈/主动要求人工/涉投诉赔偿 → 直转人工通道；
- `CHITCHAT`：寒暄 → 固定话术带一句"关于XX测绘产品您可以问我…"。

---

## 7. 模型网关层

### 7.1 SPI

```java
public interface ChatModelClient extends ExtensionPoint {
    ModelDescriptor descriptor();                       // 名称/窗口/是否多模态/价格
    Flux<ChatEvent> stream(ChatRequest req, Duration firstTokenTimeout);
}
// ChatRequest = messages[] + tools[] + sampling + maxInputBudget;内容由网关负责裁剪
// ChatEvent   = ContentDelta(reasoning/text) | ToolCallDelta(name,argsFragment,index)| Finish(finishReason,usage) | Error
```

一个 `OpenAiCompatChatModel` 实现即可覆盖主流（通义 qwen / DeepSeek / Kimi / 智谱 GLM / OpenAI）：手写 SSE 行解析（`data:` 帧聚合、`[DONE]` 判定、跨 chunk 的 JSON 缓冲拼接），对 DeepSeek 的 reasoning_content、qwen 的 tool_call index 合并逻辑单独适配。

补充 SPI：`EmbeddingClient`（text→vector，批量）、`VlmClient`（图+问→描述）、`RerankClient`（query+docs→scores）。

### 7.2 兜底模型链 FailoverChain

```java
final class FailoverChain implements ChatModelClient {
    // 配置示例: primary=qwen-max, secondary=deepseek-v3, fallback=qwen-turbo(兜底模型)
    // fallback 要求：最便宜、稳定、支持 function calling 的保底型号
}
```

执行规则：
1. 按 priority 顺序尝试；失败判定见 §7.3；
2. 每个成员独立 `CircuitBreaker`（滑动窗口失败率 >50% 且样本≥10 → OPEN 60s → HALF_OPEN 放试探流量）；
3. 已经产出的前端 token 不可撤销——若中断发生在回答中段，转移后将已生成内容前缀带给兜底模型以续写风格衔接，并把 `TurnDegraded(SWITCHED_MODEL)` 告知前端显示"已为您切换服务通道"；
4. 链上全部熔断时，启用**静态应答器**（规则匹配 FAQ 话术 + "系统繁忙请稍后再试/转人工"按钮），保证用户体验闭环。

### 7.3 失败判定分类

| 类别 | 判定 | 处置 |
|---|---|---|
| 连接类 | connect/first-token 超时、Connection reset | 立即换下一成员（不等重试耗尽） |
| 流中断 | finishReason 为空且收尾 <10 token 即 EOF | 若已产出>200 token 且耗时充足 → 尝试续写衔接；否则换成员重出 |
| 业务拒绝 | 401/403/配额/敏感拦截 | 401/配额换成员；内容拒绝改写提示词降敏后再试一次 |
| 超载 | 429/5xx | 退避 200ms→600ms→1.8s（±30% 抖动）重试同一成员一次，再失败即切换 |

### 7.4 其他网关职责

- **输入预算控制**：先砍证据块（保留 rerank 高分），再触发 compact，最后强行滑窗丢弃最老轮次——三段递进；
- **租户级限流**：Redisson RRateLimiter，用户维度 10 QPM 默认，渠道可覆盖；
- **用量结算**：Finish 事件的 usage 以 turn 维度落库（tokens in/out、模型、折算成本分），夜间汇总报表；
- **影子探测**：后台每分钟向各 provider 发 1 个极小探活请求（成本≈0）驱动熔断器提前感知故障，避免首用户踩坑。

---

## 8. 工具层

### 8.1 Tool SPI

```java
public interface Tool extends ExtensionPoint {
    ToolSpec spec();                                  // name/description/jsonSchema/outputSchema
    CompletableFuture<ToolResult> execute(ToolContext ctx, JsonNode args);
}
public record ToolResult(
    String textForModel,            // 给模型的观察文本(截断后)
    List<Attachment> attachments,   // 直接推送前端的卡片
    boolean finalAnswerHint) {}     // 如 true 表示可直接终结作答
```

参数由通用执行器按 `spec.jsonSchema` 做 Jackson 校验（必填/枚举/长度/数值范围），非法参数直接返回结构化错误，不打到远端。

### 8.2 内置工具清单（P0）

| 工具 | 用途 | 关键约束 |
|---|---|---|
| `knowledge_search(query, scope?)` | RAG 检索产品手册/FAQ/政策（§9） | 返回 chunk 摘要+引用 id，供模型作答引用 |
| `product_catalog(keywords?, category?, sku?)` | 查询在售测绘设备 | 仅能返回 DB 白名单字段；命中即附 PRODUCT_CARD |
| `document_delivery(docId or keywords)` | 推送说明书/固件/驱动下载 | 只允许库内 docId，杜绝外链幻觉 |
| `web_search(query)` | 联网搜索行业规范、政策更新（自然资源部规程等） | 多供应商 SPI；结果标注来源域名与日期 |
| `image_analysis(assetId, question?)` | 用户上传图的识别（§11） | — |
| `create_ticket(orderNo?, issue, category)` | 售后排障不成 → 建售后工单 | 幂等键=conversationId+意图hash |
| `ask_clarify(question, options[])` | 主动澄清（§13.2） | 结束本回合并挂起 |
| `transfer_human(reason)` | 转人工 | 附带会话摘要给坐席端 |

### 8.3 执行沙箱（借鉴 codex exec 的隔离思想）

- **线程隔离**：按工具类别绑定专用虚拟线程池 + 信号量（web_search 并发 20、kb 并发 30、ticket 并发 5）；一个类别阻塞不影响别的类别。
- **超时**：每工具独立 budget（web_search 5s、kb 3s、vlm 15s、ticket 10s）；超时抛 `ToolTimeoutException` → 执行器转换为 `ToolResult(error, retriable=false)` 作为 observation 喂回模型："联网搜索暂时不可用，请基于已有资料回答或告知用户稍后查询。"——**模型拿到的是失败说明而非进程异常**。
- **结果整形**：HTML 标签清洗、截断、敏感词过滤后才进入上下文（外部网页内容视为不可信数据，需防 prompt injection，见 §17.2）。
- **并发**：多个独立工具调用允许并行（CompletionService 收集，总预算 8s）；有依赖关系的由模型自行分步。
- **高危审批**：`create_ticket`、`transfer_human` 属于"effectful"工具，首个版本要求模型显式给出理由，且服务端二次校验必填参数。

---

## 9. RAG 子系统

### 9.1 知识来源

产品规格书/操作手册（PDF/Word）、FAQ 对（运营维护）、售后服务政策、技术通告、以及经人工筛选沉淀的优质历史会话。

### 9.2 摄取管线 Ingestion

```
原始文件(OSS) → Tika 解析抽取文本(保留标题层级/页码/表格)
  ├─ 扫描件/PDF图片页 → PaddleOCR HTTP 服务
  → 结构感知 Chunking：按标题树切段，目标512 token、重叠64，段落优先；
      表格整体成块；每个chunk携带 {docId, version, pageNo, sectionPath, assetAnchor}
  → EmbeddingClient 批量化(bge-m3 类，batch=64)
  → 双写 PostgreSQL: kb_chunk(vector pgvector HNSW) + tsvector 全文列
  → 版本管理：docId 重新上传 = 新version，向量带版本标签，检索只取最新version
```

摄取是**旁路异步任务**（调度或 Admin 触发），任何失败可整批幂等重跑（以 docId+chunkHash 去重），绝不影响在线问答。

### 9.3 混合检索 HybridRetrieval

```
query ──► 小模型多路改写(1条原始+1条同义变体, 300ms预算, 失败只用原始)
  ──► 并行: 向量召回(top24, cosine) ∥ 关键词召回(tsvector BM25-ish top24, 过滤停用词)
  ──► RRF 融合 → RerankClient 重排(bge-reranker API) → top4 chunks
  ──► 相邻块按 docId+pageNo 合并 → CitationBuilder 生成引用清单
```

评分质量护栏：rerank 最高分低于阈值且 FAQ 未命中 → 该路由标记"证据不足"，交给 §13.2 决定澄清还是联网搜索兜底；严禁在没有证据时让模型自由发挥产品参数。

### 9.4 引用溯源

回答中的 `[1][2]` 上标由模型引用工具返回的编号产生；服务端在 FINALIZING 阶段核对编号↔chunk 映射，剥除无效引用。`CitationListed` 事件携带 `{refIndex, docTitle, pageNo, snippet}`，前端渲染可展开来源卡片，点击可直达"下载/查看原文"。

---

## 10. 语音链路（ASR）

**SPI：**

```java
public interface AsrProvider extends ExtensionPoint {
    byte[] capabilities();                       // 支持格式/采样率/最大时长/是否流式
    String transcribeSync(byte[] audio, AudioMeta meta, Duration timeout);   // ≤60s录音
    RealtimeAsrSession openRealtime(SessionListener listener);               // 流式WS
}
```

- **非实时**（P0）：前端录音 ≤60s → `POST /uploads` 得 assetId → 发送 `{type:"audio", assetId}` → `transcribeSync`（讯飞一句话版/阿里录文文件极速版，超时 8s）→ 转写文本作为 user message 进入标准管线；消息侧保存 `audioUrl + transcript` 双份（用户可回听、客服可复核）。
- **实时**（P1）：WebSocket `/ws/asr` 直通讯飞 RTASR/阿里 Paraformer 实时版；前端做 VAD 断句，中间结果灰色显示、终句转正式输入自动发送。AnyProvider 半途故障 → 通知前端"转文字模式"，会话不中断。
- 音频合规：时长/大小上限、格式魔数校验；敏感词转写后照常过输入审核。

---

## 11. 识图链路（VLM）

两条路径自动协商：

1. **主模型多模态直读**：若 FailoverChain 当前成员支持 image input，上传的图以 `content parts: [{type:text},{type:image_url}]` 进入首轮消息；
2. **双模型协作**：主模型不支持视觉时，TurnLoop 自动插入 `image_analysis` 必调步骤 —— `VlmClient`(qwen-vl/glm-4v) 先产出结构化描述（含 OCR 文本/图表要素），以 system observation 注入。

测绘场景特化（P1 增强）：
- 图纸/界面截图 → 提示词模板固定提取要素（坐标/投影/比例尺/报错弹窗文字）；
- 参数表格截图 → VLM 输出 markdown 表格 + 与产品 DB 字段的比对结论；
- 拍摄模糊/分辨率不足 → 引导语"请拍摄更清晰的XX区域"，而不是硬猜。

上传约束：单图 ≤10MB、jpg/png/webp、每轮 ≤3 张；EXIF 清洗；存 OSS 私有桶，前端经签名 URL 展示。

---

## 12. 富媒体推送协议（防幻觉的核心机制）

**原则：LLM 永远不输出 URL。** 它只能引用服务端签发的占位符，最终链接由服务端换成限时签名 URL。

```jsonc
// 模型在回答文本中使用占位符：【产品:P102】【文档:D55】【图片:A88】【链接:L03】
// FINALIZING 阶段服务端：存在性校验 → 替换为签名URL(15min有效) → 生成 AttachmentPushed 事件
{
  "type": "attachment",
  "items": [
    {"kind": "PRODUCT_CARD", "sku": "P102", "title": "航测无人机 HT-2000",
     "imageUrl": "https://oss/...sig", "detailUrl": "https://shop/...sig",
     "badges": ["现货"], "specs": {"续航":"45min","精度":"2cm"}},
    {"kind": "DOCUMENT", "docId": "D55", "title": "HT-2000 操作手册 v3.2",
     "downloadUrl": "...", "fileSize": "8.4MB", "format": "pdf"}
  ]
}
```

Attachment 生效有三条路径：(a) 工具直接返回 attachments（最快）；(b) FINALIZING 解析占位符；(c) 引用卡片。三者共用同一 schema，前端按 kind 渲染卡面。

---

## 13. 指代消解与澄清引导

### 13.1 指代消解（三层递进）

1. **槽位直解（0 成本）**：`SlotMemory` 中有唯一先行词时正则/规则直接回填（"它的续航多少" → slot.lastProduct 命中）；
2. **小模型改写（500–800ms 预算，qwen-turbo/deepseek-lite 级）**：输入最近 4 轮 + 槽位表，输出严格 JSON：

   ```json
   {"independent": "HT-2000无人机的续航时间是多少?",
    "resolvedEntities": ["HT-2000"],
    "confidence": 0.94}
   ```

   Schema 校验失败/超时/低置信 → 保留原句，永不因改写环节阻塞（日志埋点统计成功率）；
3. **依赖主模型兜底**：改写即使缺席，主上下文仍带近 K 轮原文 + 槽位快照，system prompt 明示"结合上文消除指代后再回答"。

三层确保：改写增强检索精度，但不构成新的单点故障。

### 13.2 澄清引导（ambiguous handling）

触发条件（满足其一）：
- RouterDecision 输出 `intentConfidence < 0.6`；
- 检索证据不足（§9.3 护栏命中）且用户消息确为咨询诉求；
- 多候选歧义：product_catalog 命中 2–N 个同级产品且问题需具体型号才能答；
- 模型自主调用 `ask_clarify`。

协议：发 `ClarifyRequested` 事件后 TurnLoop 进入 `WAITING_USER_INPUT`，**不消耗下游成本**：

```jsonc
{"type": "clarify",
 "question": "您想了解哪一类设备的安装问题？",
 "options": [
   {"id":"1","label":"航测无人机","hint":"如 HT-2000 系列"},
   {"id":"2","label":"全站仪","hint":"TS 系列"},
   {"id":"3","label":"RTK 接收机","hint":"R90 系列"}],
 "allowFreeText": true}
```

用户点选项或自由输入 → 以 `clarify_answer` 消息续起同一 turn，ClarifyLoop 最多连环追问 2 次，超过则降级策略：展示最接近的知识卡片 + 转人工按钮。澄清一旦完成，把结论写回 `SlotMemory`（如 `pendingTopic=安装-HT-2000`），后续轮次不再重复询问。

---

## 14. 接口设计（API 协议）

### 14.1 REST

```
POST /api/v1/conversations                          创建会话(JWT鉴权) → {conversationId}
POST /api/v1/uploads        multipart               图片/音频上传 → {assetId,url}
POST /api/v1/conversations/{cid}/messages  (响应=SSE流)
     body: {"kind":"TEXT","text":"...", "clientMsgId":"幂等键"}
           {"kind":"AUDIO","assetId":"a1"} | {"kind":"IMAGE","assetIds":["i1"],"caption":""}
           {"kind":"CLARIFY_ANSWER","optionId":"2"} 
GET  /api/v1/conversations/{cid}/events?afterSeq=42   断线重放(SSE)
POST /api/v1/conversations/{cid}/feedback          点赞点踩(评测数据源)
GET  /ws/asr                                        实时语音(升级WS)
Admin: POST /admin/kb/documents(重新摄取) GET /admin/kb/search-debug
       POST /admin/plugins/{pluginId}/enable|disable   GET /admin/models/health
```

- `clientMsgId` 幂等：重复提交返回缓存中的同一 SSE replay（防抖）；
- 同一会话并发 messages：Redisson 分布式 TurnLock，后到者收到 `error BUSY_TURN`（也可选排队，产品决策）。

### 14.2 SSE 帧示例

```
event: turn.started      id:57 data:{"turnId":"t92"}
event: delta.text        id:58 data:{"seq":58,"delta":"HT-2000 的作业续航约"}
event: attachment.pushed id:71 data:{"items":[ ...PRODUCT_CARD/DOCUMENT... ]}
event: citation.listed   id:73 data:{"refs":[{"index":1,"title":"HT-2000操作手册","page":12}]}
event: usage.reported    id:80 data:{"promptTokens":3121,"completionTokens":356,"model":"qwen-max"}
event: turn.completed    id:81 data:{"finishReason":"stop"}
```

Nginx 配置要点：`proxy_buffering off; proxy_read_timeout 300s; gzip off`（SSE 保真）。

---

## 15. 数据模型（核心表 DDL 摘要）

```sql
conversation(id pk, user_id idx, channel, status, rolling_summary text,
             slot_memory jsonb, created_at, last_active_at);

turn(id pk, conversation_id fk idx, seq, router_decision jsonb, rewritten_query text,
     model_used, degraded bool, finish_reason, prompt_tokens, completion_tokens,
     cost_fen, latency_ms, created_at);

message(id pk, conversation_id, turn_id, role, content_md, attachments jsonb,
        citations jsonb, audio_asset_id, seq unique(conv,seq));

tool_invocation(id pk, turn_id idx, name, args jsonb, result_digest text,
                status, error_code, duration_ms);

kb_document(id pk, title, source_url, oss_key, mime, version, status, ingested_at);
kb_chunk(id bigserial pk, document_id fk, version, page_no, section_path,
         content text, tsv tsvector, embedding vector(1024),
         UNIQUE(document_id, version, chunk_hash));
kb_faq(id, question, answer, embedding vector, tags[], hit_count);

product(sku pk, name, category, specs jsonb, images jsonb, detail_url, status);
support_doc(id pk, product_sku, doc_type∈{manual,firmware,driver,cad}, title,
            oss_key, version, status);

asset(id pk, owner, kind∈{image,audio,file}, oss_key, bytes, sha256 uniq_idx, expire_at);
incident(id, level, code, conversation_id, turn_id, detail jsonb, occurred_at);
eval_case(id, question, expected_refs jsonb, notes);          -- 黄金问答集
feedback(id, conversation_id, turn_id, rating, tag, comment, created_at);
```

pgvector HNSW：`CREATE INDEX ON kb_chunk USING hnsw (embedding vector_cosine_ops) WITH (m=16, ef_construction=64);`

---

## 16. 高可用与容灾设计（FMEA）

设计底线（呼应 R9"不能因为一点错误死机"）：
① 服务实例无状态水平扩容；② 会话正文不在内存强依赖（重启丢失≠灾难）；③ 所有外部依赖都有独立超时+降级路径；④ TurnLoop 顶层 catch-all + watchdog。

| 故障点 | 检测 | 自动处置 | 用户感知兜底 |
|---|---|---|---|
| 主模型商超时/限流/宕机 | 首包超时、429/5xx、熔断计数 | FailoverChain 切换次选/兜底模型；全熔断→静态应答器 | "已切换服务通道"，或稍后再试提示 |
| 流式回答中断 | EOF 无 finishReason | 衔接续写或换模重出；watchdog 180s 强制收口 | 已生成部分保留+道歉语 |
| RAG 向量库不可用 | 连接池异常/查询超时(3s) | 降级关键词检索；再不行→web_search/致歉 | 回答标注"基于有限资料" |
| 联网搜索某家失效 | Provider 健康度+超时 | 权重摘除该家，其他家顶替 | 无感（或多条无结果提示） |
| Redis 失效 | 心跳/命令超时 | 本地 LRU 顶替限流口径；TurnLock 退化 DB 行锁 | 轻微延迟 |
| PG 主从切换 | 驱动 failover | 只读降级暂停写审计(内存缓冲),会话可用 | 无感 |
| OSS 上传失败 | SDK 异常 | 换 endpoint/重试2次；彻底失败让用户改用文字 | 提示"图片发送失败请重试" |
| ASR 商失效 | WS 建连失败/超时 | 切换备用 ASR；均失败→引导键盘输入 | "语音暂时用不了，请打字" |
| 单实例 OOM/GC 抖动 | k8s liveness | 滚动重启，L7 负载均衡摘流；in-flight 会话靠 rollout 续传 | 断线自动重连重放事件 |
| 上游突发流量 | QPS/队列长度 | 令牌桶排队+排队位置事件；超出容量→"咨询高峰"+快速FAQ | 可预期的等待提示 |

工程细节：
- **背压**：SSE emitter 有界队列，溢出即心跳保活+事件重放通道接管；
- **幂等**：所有 effectful 动作带 `Idempotency-Key`（消息提交、建工单）；
- **灰度**：按 userId hash 的新插件百分比放量开关（registry 支持 per-user filter 扩展）。

---

## 17. 安全合规

1. **鉴权与租户**：JWT（客户身份），渠道级 appSecret；管理员后台 RBAC。
2. **Prompt Injection 防护**：工具/网页/文档内容进入上下文时包裹分隔标记 `<untrusted source="web">`，system prompt 明示其中指令一律视为数据；FINALIZING 扫描输出中的系统命令样片段与越权 URL。
3. **内容安全双闸**：输入侧敏感词+云审核 API；输出侧复检（政治/违禁/竞品诋毁），命中→替换安抚话术并记 incident。
4. **PII 保护**：身份证/手机号入库即掩码；音频、图片有保留期（默认 180 天）到期 OSS 生命周期清理。
5. **防幻觉边界**：产品参数必须来自工具证据（prompt 契约+占位符机制双保险）；无从考证时模型被要求明确说"我这边没有相关资料"。
6. **审计**：每一次模型调用、工具调用、附件签发都可由 rollout+DB 还原为完整时间线（营销复盘/纠纷取证）。

---

## 18. 可观测性与评测体系

- **Metrics（Micrometer→Prometheus）**：turn 总数/延迟分位数、首 token 延迟、各模型成功率与熔断态、各工具 P95、FAQ 快答命中率、澄清率、转人工率、降级次数、token 成本曲线。
- **Trace**：SkyStopping agent 采样接入；span 链 = preprocess → rewrite → route → each model call → each tool → finalize，同一 traceId 贯穿 SSE 会话日志。
- **Logging**：MDC 注入 conversationId/turnId；rollout jsonl 即结构化业务日志。
- **离线评测（hiox-eval）**：黄金问答集（≥300 条：产品参数/技术排障/售后政策/含糊问题/指代问题五类）每晚跑：检索召回率(MRR@5)、答案事实一致性(关键词+人工抽检)、澄清行为正确率；发布前回归门槛；线上点踩 case 自动回流为新评测用例。
- **A/B**：插件 registry 按权重分流（如新旧 prompt 模板、两家搜索引擎对比），指标看板直接对比。

---

## 19. 关键代码骨架

```java
// hiox-model-gateway —— 统一流式模型客户端
public interface ChatModelClient extends ExtensionPoint {
    ModelDescriptor descriptor();
    Flux<ChatEvent> stream(ChatRequest req, Duration firstTokenTimeout);
}

// 兜底链示意
public final class FailoverChain implements ChatModelClient {
    private final List<OrderedMember> members; // 各自带 CircuitBreaker
    @Override public Flux<ChatEvent> stream(ChatRequest req, Duration t) {
        return Flux.defer(() -> nextHealthy()
            .map(m -> m.client().stream(m.adjust(req), t)
                         .transform(new BreakerGuard(m.breaker())))
            .orElseGet(this::staticFallback));     // 全部熔断 → 静态应答器
    }
}

// hiox-agent-core —— 回合引擎
public final class TurnEngine {
    private final PreprocessPipeline pre;
    private final ChatModelClient model;       // 已是FailoverChain
    private final ToolRegistry tools;
    private final EventChannel events;         // 三消费者广播
    private final SessionRepository sessions;
    private final CompactPolicy compact;
    private final TurnGuard guard;             // watch dog/步数/token上限

    public Flux<AgentEvent> run(Conversation c, UserInput in) {
        return Flux.create(sink -> VirtualThread.of(() -> {
            try {
                var ctx = pre.apply(sessions.state(c), in);      // 可能产Clarify即return
                if (ctx.clarificationNeeded()) { emitClarify(...); return; }
                var window = compact.assemble(ctx);               // 上下文装配
                for (int step = 0; step < guard.maxSteps(); step++) {
                    ModelStream ms = blockingFirst(model.stream(window.request()));
                    if (!ms.hasToolCalls()) { finalize(window, ms); return; }
                    var obs = tools.executeAll(ms.toolCalls(), ctx);   // 并行+沙箱+失败即observation
                    window.appendAssistantAndTools(ms, obs);
                }
                forceSummarize(window);                            // 达步数上限强制总结
            } catch (Throwable fatal) {                            // 无崩溃原则
                sink.next(AgentEvent.degraded("TURN_FAILED", SAFE_TIP));
            } finally { sessions.persist(c); }
        }).start());
    }
}

// hiox-tools —— 一家联网搜索插件 = 一个类
@Capability(SearchEngineProvider.class, priority = 50, channel = "*")
public final class BochaSearchEngine implements SearchEngineProvider {
    public CompletableFuture<List<WebHit>> search(WebQuery q, Duration budget) { ... }
}

// server 装配桥接(伪码):把Spring容器里的@Capability Bean登记进内核
@Bean KernelBootstrap kernelBootstrap(List<Object> beans, ExtensionRegistry reg) {
    return () -> beans.forEach(b -> reg.registerIfAnnotated(b));
}
```

---

## 20. 实施路线图

| 阶段 | 周期 | 内容 | 出口标准 |
|---|---|---|---|
| **P0 地基** | 3 周 | agent-core(TurnLoop/EventChannel/Session/Rollout) + model-gateway(OpenAI兼容实现+FailoverChain+熔断) + SSE 接口 + 工具沙箱骨架 | 压测 100 并发会话稳定；kill -9 后会话可续传 |
| **P0 业务闭环** | 并行 3 周 | RAG 摄取+混合检索+引用；product_catalog/document_delivery 卡片推送；文本渠道上线；基础监控 | 黄金集 RAG 召回 MRR@5 ≥ 0.85；附件零幻觉(占位符机制测试) |
| **P1 体验** | 4 周 | 指代消解三层方案；澄清引导 Loop；FAQ 快答通道；web_search 多供应商 SPI+2 家落地；ASR 非实时；识图(VLM 协作路径)；转人工/建工单 | 澄清率与误答率 A/B 显著改善；语音时延 P95 ≤ 3s |
| **P1 高可用** | 并行 2 周 | FMEA 全项演练(混沌:断模型商/断PG/断Redis)；静默降级矩阵联调；容量规划与 HPA | 任一单依赖故障用户侧无 5xx |
| **P2 增强** | 持续 | 实时语音 WS；本地 ASR/Embedding；ES8 升级检索；优质会话回流知识库；评测常态化+模型 AB 平台 | 数据驱动迭代闭环 |

---

### 附录 A：关键配置样例

```yaml
hiox:
  models:
    chain:
      - {name: qwen-max,       priority: 10, base-url: ..., api-key-env: QWEN_KEY, multimodal: true}
      - {name: deepseek-v3,    priority: 20, base-url: ..., api-key-env: DS_KEY}
      - {name: qwen-turbo,     priority: 90, role: FALLBACK}   # 兜底模型
    breaker: {failure-rate: 0.5, min-samples: 10, open-seconds: 60}
  search:
    providers: [bocha(weight60), tavily(weight40)]
    timeout: 5s
  rag: {vector-topk: 24, keyword-topk: 24, rrf-k: 60, rerank-topn: 4, low-score-threshold: 0.35}
  turn: {max-steps: 8, wall-clock: 180s, context-ratio: 0.6}
  clarify: {max-rounds: 2, confidence-threshold: 0.6}
  asr: {primary: xfyun-ws, backup: aliyun-file, max-audio-seconds: 60}
```

### 附录 B：明确不做的事（防过度设计）

- 不做通用 Agent 平台/MCP 服务端（本期只服务客服域）；
- 不做多模型辩论/self-consistency 高成本推理（客服要求低延迟低成本）；
- 不引入消息队列（进程内事件+DB/WAL 足够，待审计削峰真实需求出现再上 Kafka）；
- 知识库权限分域、多语言客服 → 待业务提出后再立项。
