# hi-ox-service · 海鸥测绘 AI 智能客服

测绘行业的 AI 客服智能体：产品咨询（推送产品卡片）、技术支持（推送文档下载）、售后政策（RAG 问答），并支持联网搜索、识图、语音识别、指代消解与模糊提问澄清。

> **架构设计文档：[docs/architecture/AI智能客服全量架构设计.md](docs/architecture/AI智能客服全量架构设计.md)**
>
> 核心特点：**不依赖任何 AI 框架**（无 Spring AI / LangChain4j），自研 Agent Harness。
> 设计借鉴 [openai/codex](https://github.com/openai/codex)（回合循环/rollout 持久化/流中断恢复）
> 与 [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness)（内核极小、一切皆插件）。

## 快速开始

```bash
# 1. 构建（首次约 2 分钟；JDK 21+，本仓库自带便携版 Maven，也可用系统 mvn）
./tools/apache-maven-3.9.16/bin/mvn -s tools/maven-settings.xml clean install

# 2. 启动（默认 8088；未配置任何模型 Key 时自动启用内置演示模型）
java -jar hiox-server/target/hiox-server-0.1.0-SNAPSHOT.jar

# 3. 打开演示页
#    http://localhost:8088/index.html
```

试试这些话术，对应核心能力：

| 输入 | 触发链路 |
|---|---|
| 「HT-2000 的续航怎么样？」 | 证据预取(RAG) → 工具轮 product_catalog → 产品卡片 + 文档卡片 + 引用溯源 |
| 「R90 固件怎么升级？」 | knowledge_search 证据 → 文档下载卡片 |
| 「怎么安装」 | 含糊短句 → **澄清卡片**(选项按钮) → 点选后继续作答 |
| 「我要投诉，转人工」 | 规则路由 → 不进模型直接转人工话术 |

## 接口协议（SSE）

```bash
# 创建会话
curl -sX POST localhost:8088/api/v1/conversations \
     -H 'Content-Type: application/json' \
     -d '{"userId":"u1","channel":"web"}'
# → {"conversationId":"conv_xxx"}

# 发送消息（响应为 SSE 流；中文正文建议 --data-binary @file.json 避免 shell 编码问题）
curl -sN -X POST localhost:8088/api/v1/conversations/$CID/messages \
     -H 'Content-Type: application/json;charset=UTF-8' \
     --data-binary @msg.json
```

事件帧样例（`id` 为会话内单调 seq，断线后带 `afterSeq` 调 replay 接口续传）：

```
event:turn.started      data:{"type":"turn.started","turnId":"t_x"}
event:tool.status       data:{"type":"tool.status","tool":"product_catalog","state":"finished","durationMs":5}
event:attachment.pushed data:{"type":"attachment.pushed","items":[{"kind":"PRODUCT_CARD",...},{"kind":"DOCUMENT","assetRef":"doc:D55","url":"/files/d55-ht2000-manual.txt",...}]}
event:delta.text        data:{"type":"delta.text","text":"…续航约 45 分钟…[E1]"}
event:citation.listed   data:{"type":"citation.listed","refs":[{"index":1,"docId":"D55","page":1}]}
event:usage.reported    data:{"type":"usage.reported","model":"...","promptTokens":220,"completionTokens":136}
event:turn.completed    data:{"type":"turn.completed","finishReason":"stop"}
```

其他端点：`POST /api/v1/uploads`(multipart 图片/音频) · `GET /api/v1/assets/{id}` ·
`GET /api/v1/conversations/{cid}/events?afterSeq=`(重放) ·
运维: `GET /admin/plugins`、`POST /admin/plugins/{id}/disable`、`GET /admin/models/health`、`GET /admin/tools`

## 接入真实模型（兜底链）

配置环境变量后写入 `application.yml`（顺序即优先级，末位为兜底模型）：

```yaml
hiox:
  models:
    providers:
      - { name: qwen-max,    base-url: https://dashscope.aliyuncs.com/compatible-mode/v1,
          api-key-env: QWEN_API_KEY, priority: 10, multimodal: true }
      - { name: deepseek-chat, base-url: https://api.deepseek.com/v1,
          api-key-env: DEEPSEEK_API_KEY, priority: 20 }
      - { name: qwen-turbo,  role: FALLBACK, priority: 90,
          base-url: https://dashscope.aliyuncs.com/compatible-mode/v1, api-key-env: QWEN_API_KEY }
```

供应商非空时演示模型自动退场。一个 OpenAI 兼容实现覆盖通义/DeepSeek/Kimi/GLM/OpenAI；
每家独立熔断器（连续失败率>50% 且样本≥10 → OPEN 60s → 半开试探），
已开始输出内容后的失败绝不静默切换成员（防止重复内容）；全熔断时回静态应答器。

可选能力开关（配好即生效，不配自动跳过）：`TAVILY_API_KEY`(联网搜索)、`ALIYUN_ASR_KEY`(语音识别)。

## 工程结构

```
hiox-common         错误码/熔断器/JSON/扩展点标记            （零业务）
hiox-model-gateway  ChatModel SPI·OpenAI兼容SSE解析·FailoverChain  （零Spring）
hiox-agent-core     ★自研Harness: TurnLoop/事件通道/Rollout/工具沙箱/前置管道  （零Spring）
hiox-rag            分块·词法混合检索(bigram倒排)·摄取        （pgvector适配位预留）
hiox-tools          web_search/product_catalog/document_delivery/knowledge_search/
                    ask_clarify/create_ticket + 占位符解析器
hiox-media          AsrProvider SPI + 分发器(多厂商failover)
hiox-server         Spring装配·REST/SSE接口·演示页·运维端点
```

### 如何扩展一家联网搜索服务商（零修改既有代码）

```java
@Capability(SearchEngineProvider.class, priority = 30)  // 数字越小越先被尝试
public final class BochaSearchEngine implements SearchEngineProvider {
    public String name() { return "bocha"; }
    public boolean configured() { return System.getenv("BOCHA_API_KEY") != null; }
    public CompletableFuture<List<WebHit>> search(WebQuery q, Duration budget) { ... }
}
```

把它注册进 `ExtensionRegistry` 即被 `WebSearchTool` 自动编排。

## 测试

26 个自动化用例覆盖：SSE 协议解析（跨包切分/tool_call 合并/[DONE] 缺失容错）、
熔断器状态机、兜底链转移矩阵（连接失败/过载退避/中段锁死/参数非法不重试）、
脚本化回合测试（工具轮→卡片→占位符终态 / 澄清挂起恢复 / 人工路由）、
沙箱超时隔离、词法检索、以及 3 个真实 HTTP 冒烟（随机端口起完整 Spring 上下文）。

```bash
mvn test                     # 全量
mvn -pl hiox-agent-core test # 单模块
```

## 云部署形态（存储 / 对象存储 / 文档解析）

后端所有存储都走端口接口，两种形态按配置切换，业务代码零改动：

| 能力 | memory + local（默认，开箱即跑） | postgres + minio（生产） |
|---|---|---|
| 会话/槽位/澄清挂起 | 进程内存 | `PgSessionRepository`（busy 条件更新实现跨副本回合互斥，崩溃残留 6 分钟可抢占自愈） |
| 事件流水(Rollout) | 本地 jsonl（codex 式） | `rollout_event` 表（jsonb，多副本可安全重放） |
| 知识库 RAG | bigram 词法检索 | **pgvector(HNSW) + tsvector 双路融合检索器**（配 `hiox.embed` 后向量路自动激活） |
| 产品/文档白名单 | 内存种子 | product/support_doc 表（首启幂等播种演示数据） |
| 图片/语音资产 | 本地磁盘+站内回源 | MinIO 私有桶 + 15min 预签名 URL（302 跳转） |

一键拉起依赖：

```bash
docker compose up -d        # postgres(pgvector/pg16, 5432) + minio(9000/控制台9001)
```

然后改 `application.yml`：`hiox.store.mode: postgres`、`hiox.oss.mode: minio`，
并导出 `MINIO_ACCESS_KEY=MINIO_ACCESS_KEY`(`minioadmin`)、`MINIO_SECRET_KEY`(minioadmin)。
Schema 由 `db/schema.sql` 首启幂等安装（pgvector 缺失时自动降级为关键词路）。

### 文档解析上传即摄取

```bash
# PDF/Word/TXT/MD 均可；Tika 解析(保留页码锚点)，原文件归档对象存储 kb/{docId}/
curl -X POST localhost:8088/admin/kb/documents -F "file=@产品手册.pdf" -F "docId=D99"
curl localhost:8088/admin/kb/stats                    # 各文档 chunk 数量
curl -X DELETE localhost:8088/admin/kb/documents/D99  # 下线某文档
```

同 docId 重复上传 = 幂等重摄取。扫描件 PDF 在配置 `PADDLE_OCR_URL` 后自动走 OCR 兜底。

## 当前边界（P1 路线图见架构文档 §20）

- 知识库检索：pgvector 路需配置 `hiox.embed`（bge-m3 等 /embeddings 服务）+ 空 KB 首次摄取后自动生效；未配置时自动关键词路；
- 集成冒烟测试通过 `test` profile 强制走演示模型，与真实供应商解耦（可离线回归）；
- ASR 阿里云 provider 为协议骨架，实时 WS 链路待接入；
- compact 采用"滑窗裁剪"策略，小模型摘要压缩待接。
