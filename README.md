# hi-ox-service · 海鸥测绘 AI 智能客服

测绘行业的 AI 客服智能体：产品咨询（推送产品卡片）、技术支持（推送文档下载）、售后政策（RAG 问答），
并支持联网搜索、识图、语音识别、指代消解与模糊提问澄清。**Agent Harness 全链路自研**——
不依赖任何 AI 框架（无 Spring AI / LangChain4j），从回合循环、事件协议、工具沙箱到模型网关均为本仓库实现。

> **架构设计文档：[docs/architecture/AI智能客服全量架构设计.md](docs/architecture/AI智能客服全量架构设计.md)**

## 快速开始

```bash
# 1. 构建（首次约 2 分钟；JDK 21+，本仓库自带便携版 Maven，也可用系统 mvn）
./tools/apache-maven-3.9.16/bin/mvn -s tools/maven-settings.xml clean install

# 2. 启动（默认 8088；模型管理处未配置模型时自动启用内置演示模型）
java -jar hiox-server/target/hiox-server-0.1.0-SNAPSHOT.jar

# 3. 运营后台（模型/知识库/FAQ/SKILL 等全部可视化配置）
#    http://localhost:8088/admin
#    对话演示页
#    http://localhost:8088/index.html
```

试试这些话术，对应核心能力：

| 输入 | 触发链路 |
|---|---|
| 「HT-2000 的续航怎么样？」 | 证据预取(RAG) → 工具轮知识检索 → 引用溯源（[E1] 角标） |
| 「R90 固件怎么升级？」 | 检索证据 → 文档卡片 |
| 「不好用」 | 含糊短句 → **澄清卡片**（选项按钮/自由输入）→ 点选后继续作答 |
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
event:tool.status       data:{"type":"tool.status","tool":"knowledge_search","state":"finished","durationMs":845}
event:delta.text        data:{"type":"delta.text","text":"…续航约 45 分钟…[E1]"}
event:clarify.requested data:{"type":"clarify.requested","question":"请问出故障的是哪类设备？","options":[…]}
event:clarify.answered  data:{"type":"clarify.answered","question":"…","optionId":"rtk","optionLabel":"RTK 接收机"}
event:citation.listed   data:{"type":"citation.listed","refs":[{"index":1,"docId":"D55","page":1}]}
event:usage.reported    data:{"type":"usage.reported","model":"deepseek-v4-flash","promptTokens":220,"completionTokens":136}
event:turn.completed    data:{"type":"turn.completed","finishReason":"stop","turnSeq":9}
```

其他端点：`POST /api/v1/uploads`(multipart 图片/音频) · `GET /api/v1/assets/{id}` ·
`GET /api/v1/conversations/{cid}/events?afterSeq=`(重放) ·
运维：`GET /admin/plugins`、`POST /admin/plugins/{id}/disable`、`GET /admin/models/health`、`GET /admin/tools`

## 模型接入（模型管理，无需改配置）

对话模型与向量模型**统一在运营后台「模型管理」维护**（`sys_model_config` 表），保存即热生效：

- **协议格式**：一条模型可选 `Chat Completions(/chat/completions)`、
  `Anthropic Messages(/v1/messages)`、`Responses(/responses)` 三种 API 形态，按模型路由到对应网关客户端；
- **优先级链**：多条对话模型按 `priority` 升序构成兜底链，请求按序发起；
  成员异常（尚未产出内容前）自动降级到下一条，已完成输出的失败不切换（防重复内容）；
  每成员独立熔断（失败率>50% 且样本≥10 → OPEN 60s → 半开试探），恢复后自动回切高优先级；
- **最长输出/上下文**：可配置 `max_output_tokens`（不填=不限）与上下文窗口，弹窗提供常用档位快捷选择；
- **连通性测试**：列表行内「测试连接」按该模型协议发起一次最小请求，返回真实耗时与失败原因；
- 全链耗尽时回静态应答器，服务不中断。

可选能力开关（配好即生效，不配自动跳过）：`TAVILY_API_KEY` / 智谱搜索（联网搜索）、`ALIYUN_ASR_KEY`（语音识别）。

## 工程结构

```
hiox-common         错误码/熔断器/JSON/扩展点标记                       （零业务）
hiox-model-gateway  多协议客户端（Chat Completions/Anthropic/Responses）· SSE 翻译层 · FailoverChain （零 Spring）
hiox-agent-core     ★自研 Harness：TurnLoop/事件总线/Rollout/工具沙箱与三阶段执行/前置管道/Span 追踪 （零 Spring）
hiox-rag            分块·摄取·FAQ 解析·切片策略                         （向量端口对接 Milvus）
hiox-tools          knowledge_search / web_search / ask_clarify / skill / read_skill_file
hiox-media          AsrProvider SPI + 分发器（多厂商 failover）
hiox-storage        MySQL（MyBatis-Plus + XML Mapper）/Milvus/对象存储/Leaf 发号
hiox-server         Spring 装配 · REST/SSE · 运营后台（Thymeleaf + Vue3）· 运维端点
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

## 运营后台

同一端口下的可视化控制台（`/admin`）：

| 菜单 | 能力 |
|---|---|
| 数据概览 | 知识库/文档/切片/会话规模、近 14 天趋势（新增 + **活跃会话**，活跃由 Redis 按日统计定时落盘）、最近会话动态 |
| 对话审计 | 会话分页检索（关键词 + 创建时间范围）、轮次/事件回放（**全量事件 + 时间顺序 + 可读摘要**）、**Step/Span 追踪**（Turn 内 LLM/工具调用树） |
| 反馈效果 | 好评/差评统计与趋势、逐条反馈审计 |
| 问答管理 | FAQ 列表检索、新建/编辑、启停（禁用项不参与检索）、批量删除、FAQ 文档导入（自动切分问答对并向量化入库） |
| 知识中心 | 知识库与文档管理（启停开关/切片策略/切片浏览器/**在线预览**/下载/重命名）、检索测试 |
| 模型管理 | 对话与向量模型配置（协议/优先级/上下文/最长输出）、测试连接、启停热生效 |
| SKILL | SKILL.md 在线管理（新建/编辑/ZIP 上传/查看），**启停**：禁用后新会话目录过滤，老会话触发时自动跳过 |
| 插件 | 扩展点注册表运行时视图与启停 |

### 知识库文档

```bash
# 上传即摄取（PDF/Word/Excel/PPT/TXT/MD…）：Tika 解析（保留页码锚点）→ 切片 → 向量化；原文件归档
curl -X POST localhost:8088/admin/kb/documents -F "file=@产品手册.pdf" -F "libraryId=1000401"
curl localhost:8088/admin/api/kb/documents            # 文档清单（含状态/切片数）
```

- **在线预览**（后台文档列表「更多 → 预览」新窗口打开，按类型渲染）：
  PDF 走浏览器内置阅读器；Markdown 渲染成排版页；Excel/CSV 渲染成电子表格网格（列标/行号/多 Sheet）；
  Word/PPT 等由服务端抽取渲染只读预览页；未知类型不提供预览入口；
- 重复上传 = 幂等覆盖并重新切片；扫描件 PDF 配置 `PADDLE_OCR_URL` 后自动走 OCR；
- 不同知识库可绑定不同向量模型，摄取与检索按库路由，互不干扰。

## 测试

自动化用例覆盖：SSE 协议解析（跨包切分/tool_call 合并/[DONE] 缺失容错）、熔断器状态机、
兜底链转移矩阵（连接失败/过载退避/中段锁死/参数非法不重试）、脚本化回合测试
（工具轮→卡片→占位符终态 / 澄清挂起恢复 / 人工路由）、工具沙箱超时与参数校验隔离、
上下文布局、词法检索，以及真实 HTTP 冒烟（随机端口起完整 Spring 上下文）。

```bash
mvn test                     # 全量
mvn -pl hiox-agent-core test # 单模块
```

## 云部署形态（存储 / 对象存储 / 文档解析）

后端所有存储都走端口接口，两种形态按配置切换，业务代码零改动：

| 能力 | memory + local（默认，开箱即跑） | mysql + minio（生产） |
|---|---|---|
| 会话/槽位/澄清挂起 | 进程内存 | `MySqlSessionRepository`（busy 条件更新实现跨副本回合互斥，崩溃残留 6 分钟可抢占自愈） |
| 事件流水(Rollout) | 本地 jsonl | `chat_rollout_event` 表（JSON，多副本安全重放；序号从持久化续接） |
| Step/Span 追踪 | 关闭（NOOP） | `chat_turn_span` 表（Turn 内 LLM/工具调用树） |
| 知识库 RAG | 内存实现 | **Milvus 双路向量检索（FAQ 问答 + KB 分块）+ MySQL FULLTEXT(ngram) 关键词召回** |
| 产品/文档白名单 | 内存种子 | product/support_doc 表（首启幂等播种演示数据） |
| 图片/语音资产 | 本地磁盘+站内回源 | MinIO 私有桶 + 15min 预签名 URL（302 跳转） |
| 活跃会话统计 | 关闭 | Redis 按日集合实时计数 + 定时落盘 `ops_stat_daily` |

一键拉起依赖：

```bash
docker compose up -d        # mysql(8.0, 3306) + minio(9000/控制台9001) + redis(6379)；Milvus 用外接实例
```

然后改 `application.yml`：`hiox.store.mode: mysql`、`hiox.oss.mode: minio`，
并导出 `MINIO_ACCESS_KEY`(minioadmin)、`MINIO_SECRET_KEY`(minioadmin)。
Schema 由 `db/schema.sql` 首启幂等安装（MySQL 8，索引内联建表），存量库自动补列迁移。

## 当前边界（P1 路线图见架构文档 §20）

- ASR 阿里云 provider 为协议骨架，实时 WS 链路待接入；
- 上下文压缩采用"滑窗裁剪 + 摘要"策略，小模型主动压缩待接；
- Office 文档预览为服务端文本渲染（原始版式请下载查看），暂未接入 PDF 转换；
- 表格预览单表上限 500 行 × 60 列（超出截断提示）。
