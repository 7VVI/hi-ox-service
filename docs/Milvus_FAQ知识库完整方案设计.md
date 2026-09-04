# Milvus FAQ 知识库完整方案设计

> 基于 4 份产品 FAQ 文档，使用 Milvus 作为向量存储，构建"向量检索 + 标量预过滤"的混合知识库，最终以标准 Tool 形式接入 Agent 体系。
>
> 技术栈：Java + Milvus SDK 2.4+ + Apache Tika 2.x + Embedding 模型

---

## 1. 方案概述

### 1.1 目标

- 将 4 份 FAQ 文档（RTK、海洋产品线、三维产品、全站仪）解析为结构化问答对；
- 入库 Milvus：**只对"问题"做向量化**，用问题向量匹配问题，命中后返回对应答案；
- 检索链路支持**标量预过滤**（产品线分区、型号、错误码精确匹配）+ 向量语义检索的多路召回；
- 封装为知识库 Tool，供 Agent 调用。

### 1.2 整体架构

```
┌─────────────────────────────────────────────────────────────┐
│                        入库管道（离线）                        │
│                                                              │
│  4份docx ──Tika解析──> 问答对识别 ──> 结构化抽取 ──> 向量化    │
│                                                     │        │
│                                                     ▼        │
│                                              分区批量写入      │
│                                                     │        │
└─────────────────────────────────────────────────────┼────────┘
                                                      ▼
┌─────────────────────────────────────────────────────────────┐
│                      Milvus Collection                       │
│                                                              │
│   分区: RTK │ MARINE │ THREE_D │ TOTAL_STATION               │
│   向量索引: HNSW + COSINE    标量索引: 倒排(过滤字段)          │
│                                                              │
└──────────────────────────────┬──────────────────────────────┘
                               │
┌──────────────────────────────┼──────────────────────────────┐
│                        检索链路（在线）                       │
│                                                              │
│  用户问题 ──> ①查询理解(结构化抽取)                            │
│         ──> ②多路召回: 分区+标量过滤+向量 / 精确命中 / 全文     │
│         ──> ③RRF融合 ──> ④重排 ──> ⑤阈值+三级降级             │
│         ──> 返回问答对 / 未命中                               │
│                                                              │
└─────────────────────────────────────────────────────────────┘
```

### 1.3 数据源分析

| 文档 | 段落数 | 格式特征 | 产品线标识 |
|---|---|---|---|
| RTK常见问题与解决方法 | 157 | `问题描述：解决方案`（冒号分隔，同行） | `RTK` |
| 海洋产品线常见问题与解决方案手册 | 109 | `问题？ 答：解决方案` | `MARINE` |
| 三维产品常见问题及解决方法 | 83 | `问题：\n解决方案`（跨段落） | `THREE_D` |
| 全站仪常见问题及解决方案 | 46 | 分类 + `问题表现：…解决方案：…` | `TOTAL_STATION` |

---

## 2. Milvus Collection 设计

### 2.1 Schema

```
Collection: faq_knowledge（按产品线分区）

字段             类型              说明
─────────────────────────────────────────────────────────────
id              INT64            主键，自增
question        VARCHAR(1024)    问题文本（向量化对象）
answer          VARCHAR(8192)    答案文本（返回给用户）
product_line    VARCHAR(64)      产品线：RTK / MARINE / THREE_D / TOTAL_STATION
                                 （同时作为分区字段）
category        VARCHAR(256)     大类，如"账号、授权与网络问题"
problem_type    VARCHAR(64)      问题类型枚举：AUTH / CONNECT / DATA /
                                 OPERATE / HARDWARE / CONSULT
models          ARRAY<VARCHAR>   涉及型号，如 [HD-310, HD-MAX, M300]
error_codes     ARRAY<VARCHAR>   报错/提示关键词，如 ["未授权","接收机已过期"]
keywords        ARRAY<VARCHAR>   补充关键词（流量、CORS、注册码…）
source          VARCHAR(256)     来源文档（溯源 + 幂等重灌用）
embedding       FLOAT_VECTOR     问题向量，维度对齐 Embedding 模型（如 1536）
```

**设计要点：**

- `product_line` 做分区（Partition）：最快的"非向量过滤"，物理隔离，检索时指定分区后其他产品线不参与计算；
- `models` / `error_codes` 做数组字段：FAQ 中大量"型号+症状"型问题，数组 + 包含查询可精确命中；
- `problem_type` 枚举化：授权、连接、数据类问题解法路径不同，可作为过滤和路由依据；
- 只对 `question` 向量化，避免答案文本干扰语义检索精度。

### 2.2 建 Collection（Java）

```java
FieldType id       = FieldType.newBuilder().withName("id")
    .withDataType(DataType.Int64).withPrimaryKey(true).withAutoID(true).build();
FieldType question = FieldType.newBuilder().withName("question")
    .withDataType(DataType.VarChar).withMaxLength(1024).build();
FieldType answer   = FieldType.newBuilder().withName("answer")
    .withDataType(DataType.VarChar).withMaxLength(8192).build();
FieldType line     = FieldType.newBuilder().withName("product_line")
    .withDataType(DataType.VarChar).withMaxLength(64).build();
FieldType category = FieldType.newBuilder().withName("category")
    .withDataType(DataType.VarChar).withMaxLength(256).build();
FieldType type     = FieldType.newBuilder().withName("problem_type")
    .withDataType(DataType.VarChar).withMaxLength(64).build();
FieldType models   = FieldType.newBuilder().withName("models")
    .withDataType(DataType.Array).withElementType(DataType.VarChar)
    .withMaxCapacity(20).withMaxElementLength(64).build();
FieldType codes    = FieldType.newBuilder().withName("error_codes")
    .withDataType(DataType.Array).withElementType(DataType.VarChar)
    .withMaxCapacity(20).withMaxElementLength(64).build();
FieldType kws      = FieldType.newBuilder().withName("keywords")
    .withDataType(DataType.Array).withElementType(DataType.VarChar)
    .withMaxCapacity(20).withMaxElementLength(64).build();
FieldType source   = FieldType.newBuilder().withName("source")
    .withDataType(DataType.VarChar).withMaxLength(256).build();
FieldType vec      = FieldType.newBuilder().withName("embedding")
    .withDataType(DataType.FloatVector).withDimension(1536).build();

client.createCollection(CreateCollectionParam.newBuilder()
    .withCollectionName("faq_knowledge")
    .withFieldTypes(List.of(id, question, answer, line, category, type,
                            models, codes, kws, source, vec))
    .build());

// 创建 4 个产品分区
for (String p : List.of("RTK", "MARINE", "THREE_D", "TOTAL_STATION")) {
    client.createPartition(CreatePartitionParam.newBuilder()
        .withCollectionName("faq_knowledge").withPartitionName(p).build());
}
```

### 2.3 索引设计（向量 + 标量都要建）

```java
// 1. 向量索引：HNSW + COSINE（数据量小，召回好、查询快）
client.createIndex(CreateIndexParam.newBuilder()
    .withCollectionName("faq_knowledge").withFieldName("embedding")
    .withIndexType(IndexType.HNSW).withMetricType(MetricType.COSINE)
    .withExtraParam("{\"M\":16,\"efConstruction\":200}").build());

// 2. 标量字段倒排索引：过滤速度的关键
for (String f : List.of("product_line", "category", "problem_type",
                         "models", "error_codes", "keywords")) {
    client.createIndex(CreateIndexParam.newBuilder()
        .withCollectionName("faq_knowledge").withFieldName(f)
        .withIndexType(IndexType.INVERTED).build());
}

// 3. 加载
client.loadCollection(LoadCollectionParam.newBuilder()
    .withCollectionName("faq_knowledge").build());
```

| 项 | 推荐值 | 说明 |
|---|---|---|
| 索引类型 | `HNSW` | 几百条数据，召回好、查询快 |
| 距离度量 | `COSINE` | 文本语义检索首选 |
| HNSW 参数 | `M=16, efConstruction=200` | 建图质量 |
| 检索参数 | `ef=64, topK=20` | 召回阶段取 20 条进融合 |
| 相似度阈值 | 余弦 ≥ 0.55 | 低于阈值视为未命中，走降级 |

---

## 3. 入库管道：Tika 解析 → 问答对识别 → 写入

### 3.1 Maven 依赖

```xml
<!-- Tika：docx 解析 -->
<dependency>
    <groupId>org.apache.tika</groupId>
    <artifactId>tika-core</artifactId>
    <version>2.9.2</version>
</dependency>
<dependency>
    <groupId>org.apache.tika</groupId>
    <artifactId>tika-parsers-standard-package</artifactId>
    <version>2.9.2</version>
</dependency>
<!-- Milvus SDK -->
<dependency>
    <groupId>io.milvus</groupId>
    <artifactId>milvus-sdk-java</artifactId>
    <version>2.4.1</version>
</dependency>
```

### 3.2 第①步：Tika 解析

```java
public class TikaDocReader {

    private final AutoDetectParser parser = new AutoDetectParser();

    /** 解析为段落级文本，保留换行结构（后续切分依赖它） */
    public String parse(Path docxPath) throws Exception {
        try (InputStream is = Files.newInputStream(docxPath)) {
            // -1 表示不限文本长度，防止大文档被截断
            BodyContentHandler handler = new BodyContentHandler(-1);
            Metadata metadata = new Metadata();
            parser.parse(is, handler, metadata, new ParseContext());
            return handler.toString();   // docx 段落以 \n 分隔
        }
    }
}
```

> 4 份文档均无表格，Tika 段落级纯文本输出完全适用。

### 3.3 第②步：问答对识别（策略模式，按文档格式分派）

统一输出结构：

```java
public class FaqEntry {
    String question;
    String answer;
    String productLine;   // RTK / MARINE / THREE_D / TOTAL_STATION
    String category;      // 所属大类标题
    // 结构化抽取字段（第③步填充）
    List<String> models;
    List<String> errorCodes;
    List<String> keywords;
    String problemType;
}
```

分类标题识别（4 份文档通用）：

```java
// 匹配 "一、 账号、授权与网络问题 (1-45)" / "1. 注册码与授权问题"
private static final Pattern CATEGORY =
    Pattern.compile("^(?:[一二三四五六七八九十]+、|\\d+\\.\\s*)(.+)");
```

**RTK 格式（冒号分隔，同行）：**

```java
public List<FaqEntry> parseRtk(String text) {
    List<FaqEntry> result = new ArrayList<>();
    String category = "";
    for (String line : text.split("\n")) {
        line = line.trim();
        if (line.isEmpty()) continue;

        Matcher m = CATEGORY.matcher(line);
        if (m.matches()) { category = m.group(1); continue; }

        int idx = line.indexOf('：');
        if (idx > 5 && idx < line.length() - 1) {   // 冒号前有足够文字才算问题
            result.add(new FaqEntry(
                line.substring(0, idx).trim(),
                line.substring(idx + 1).trim(),
                "RTK", category));
        }
    }
    return result;
}
```

**海洋格式（问号 + "答："）：**

```java
public List<FaqEntry> parseMarine(String text) {
    List<FaqEntry> result = new ArrayList<>();
    String category = "";
    for (String line : text.split("\n")) {
        line = line.trim();
        if (line.isEmpty()) continue;

        Matcher m = CATEGORY.matcher(line);
        if (m.matches()) { category = m.group(1); continue; }

        int qi = line.indexOf('？');
        int ai = line.indexOf("答：");
        if (qi > 0 && ai > qi) {
            result.add(new FaqEntry(
                line.substring(0, qi + 1).trim(),
                line.substring(ai + 2).trim(),
                "MARINE", category));
        }
    }
    return result;
}
```

**三维格式（跨行，状态机累积）：**

```java
public List<FaqEntry> parseThreeD(String text) {
    List<FaqEntry> result = new ArrayList<>();
    String category = "";
    String pendingQuestion = null;
    StringBuilder answerBuf = new StringBuilder();

    for (String line : text.split("\n")) {
        line = line.trim();
        if (line.isEmpty()) continue;

        Matcher m = CATEGORY.matcher(line);
        if (m.matches()) {
            flush(pendingQuestion, answerBuf, category, "THREE_D", result);
            pendingQuestion = null;
            category = m.group(1);
            continue;
        }

        if (line.endsWith("：")) {                    // 以冒号结尾 → 新问题
            flush(pendingQuestion, answerBuf, category, "THREE_D", result);
            pendingQuestion = line;
            answerBuf.setLength(0);
        } else if (pendingQuestion != null) {          // 否则归入当前答案
            answerBuf.append(line).append(" ");
        }
    }
    flush(pendingQuestion, answerBuf, category, "THREE_D", result);
    return result;
}

private void flush(String q, StringBuilder ans, String cat,
                   String line, List<FaqEntry> out) {
    if (q != null && ans.length() > 0) {
        out.add(new FaqEntry(q, ans.toString().trim(), line, cat));
    }
}
```

**全站仪格式（"问题表现：/解决方案："双标记切块）：**

```java
public List<FaqEntry> parseTotalStation(String text) {
    List<FaqEntry> result = new ArrayList<>();
    String category = "";
    String question = null;
    StringBuilder answerBuf = new StringBuilder();

    for (String line : text.split("\n")) {
        line = line.trim();
        if (line.isEmpty()) continue;

        Matcher m = CATEGORY.matcher(line);
        if (m.matches() && !line.startsWith("问题")) {
            if (question != null) {
                result.add(new FaqEntry(question, answerBuf.toString().trim(),
                                        "TOTAL_STATION", category));
                question = null; answerBuf.setLength(0);
            }
            category = m.group(1);
            continue;
        }
        if (line.startsWith("问题表现：")) {
            if (question != null) {
                result.add(new FaqEntry(question, answerBuf.toString().trim(),
                                        "TOTAL_STATION", category));
                answerBuf.setLength(0);
            }
            question = line.substring(5).trim();
        } else if (line.startsWith("解决方案：")) {
            String rest = line.substring(5).trim();
            if (!rest.isEmpty()) answerBuf.append(rest).append(" ");
        } else if (question != null) {
            answerBuf.append(line).append(" ");
        }
    }
    if (question != null) {
        result.add(new FaqEntry(question, answerBuf.toString().trim(),
                                "TOTAL_STATION", category));
    }
    return result;
}
```

> **质量检查要求**：首次跑完必须输出每个文档的切分条数，并把"未匹配行"写入日志人工过一遍，再补规则。少量不规则行漏切不影响整体召回，但要能看见漏了什么。

### 3.4 第③步：结构化字段抽取

```java
public class FaqFieldExtractor {

    // 型号：字母+数字组合，如 HD-310、M300、L10、S3、V1.3
    private static final Pattern MODEL =
        Pattern.compile("\\b[A-Z]{1,5}-?\\d{2,4}[A-Za-z]*\\b|\\b[VLMS]\\d+(?:\\.\\d+)?\\b");

    // 错误码/提示语：引号内的内容
    private static final Pattern QUOTED = Pattern.compile("[“\"]([^”\"]{2,20})[”\"]");

    public void enrich(FaqEntry e) {
        String full = e.getQuestion() + " " + e.getAnswer();
        e.setModels(extract(MODEL, full));
        e.setErrorCodes(extract(QUOTED, full));
        e.setProblemType(classifyType(full));
    }

    private List<String> extract(Pattern p, String text) {
        Set<String> set = new LinkedHashSet<>();
        Matcher m = p.matcher(text);
        while (m.find()) set.add(m.group(1) != null ? m.group(1) : m.group());
        return new ArrayList<>(set);
    }

    private String classifyType(String full) {
        if (full.matches(".*(注册码|授权|过期|激活).*"))   return "AUTH";
        if (full.matches(".*(连接|连不上|掉线|网络|热点).*")) return "CONNECT";
        if (full.matches(".*(导出|导入|数据|文件).*"))     return "DATA";
        if (full.matches(".*(硬件|电池|螺旋桨|屏幕|天线).*")) return "HARDWARE";
        return "OPERATE";
    }
}
```

> 规则抽取对约 400 条数据足够；追求更高抽取质量时，可把 `enrich` 换成一次批量 LLM 调用。

### 3.5 第④步：去重 + 向量化

```java
// 去重：问题文本归一化后去重
Set<String> seen = new HashSet<>();
entries.removeIf(e -> !seen.add(normalize(e.getQuestion())));

// 向量化：批量调 Embedding，维度必须与 Collection 的 dimension 一致
public interface EmbeddingService {
    List<List<Float>> embedBatch(List<String> texts);  // 建议每批 25~50 条
}
```

> 只对 `question` 做向量化（"按问题匹配问题"的设计）。

### 3.6 第⑤步：分区批量写入 + 校验

```java
public void ingest(List<FaqEntry> entries, MilvusServiceClient client) {
    Map<String, List<FaqEntry>> byLine = entries.stream()
        .collect(Collectors.groupingBy(FaqEntry::getProductLine));

    byLine.forEach((line, list) -> {
        // 1. 幂等：先删该来源旧数据，重灌不产生脏数据
        client.delete(DeleteParam.newBuilder()
            .withCollectionName("faq_knowledge")
            .withExpr("source like \"" + line + "%\"").build());

        // 2. 分批插入（含向量时每批 100~200 条）
        for (List<FaqEntry> batch : Lists.partition(list, 100)) {
            client.insert(InsertParam.newBuilder()
                .withCollectionName("faq_knowledge")
                .withPartitionName(line)
                .withFields(buildFields(batch))
                .build());
        }
    });

    client.flush(FlushParam.newBuilder()
        .withCollectionNames(List.of("faq_knowledge")).build());

    // 3. 校验：总数对账
    long total = countAll(client);
    if (total != entries.size()) {
        throw new IllegalStateException(
            "入库条数不一致：期望 " + entries.size() + "，实际 " + total);
    }
}
```

**入库冒烟测试用例：**

| 查询 | 期望 |
|---|---|
| "注册码过期了怎么办"（分区=RTK） | 命中注册码类问题 |
| `array_contains(models, "HD-310")` | 精确命中测深仪软件版本条目 |
| "推进器打铁声"（分区=海洋） | 命中轴承/螺旋桨条目 |

### 3.7 主流程串联

```java
public static void main(String[] args) throws Exception {
    TikaDocReader reader = new TikaDocReader();
    Map<String, FaqParser> parsers = Map.of(
        "RTK常见问题与解决方法", new RtkParser(),
        "海洋产品线常见问题与解决方案手册", new MarineParser(),
        "三维产品常见问题及解决方法", new ThreeDParser(),
        "全站仪常见问题及解决方案", new TotalStationParser());

    List<FaqEntry> all = new ArrayList<>();
    for (var e : parsers.entrySet()) {
        String text = reader.parse(Path.of(e.getKey() + ".docx"));
        List<FaqEntry> items = e.getValue().parse(text);
        items.forEach(fieldExtractor::enrich);
        all.addAll(items);
        System.out.println(e.getKey() + " 切分条数：" + items.size());
    }

    ingest(dedup(all), milvusClient);
}
```

---

## 4. 检索链路设计（五步）

```
用户问题
  │ ① 查询理解（LLM 抽取结构化条件）
  ▼
{product_line, models[], error_code, symptom}
  │ ② 多路召回
  ├─ 路A：分区 + 标量过滤 + 向量检索
  ├─ 路B：型号/错误码精确命中（array_contains，无向量）
  └─ 路C（可选）：BM25 全文（Milvus 2.5+）
  │ ③ RRF 融合
  ▼
候选集 → ④ 重排（LLM/Cross-Encoder）→ ⑤ 阈值 + 三级降级
  ▼
返回结果 / 未命中兜底
```

### 4.1 第①步：查询理解

检索前用一次轻量 LLM 调用，把口语化问题抽成结构化条件：

```
从用户问题中提取检索条件，输出 JSON：
{"product_line":"RTK|MARINE|THREE_D|TOTAL_STATION|null",
 "models":[], "error_code":"", "symptom":"核心症状描述"}
无法确定的字段填 null/空，不要猜测。
```

输出封装为查询对象：

```java
public class FaqQuery {
    String productLine;      // 可空
    List<String> models;     // 可空
    String errorCode;        // 可空
    String symptom;          // 症状描述，用于向量化
}
```

### 4.2 第②步：多路召回

**路A：先过滤后向量（标量预过滤的核心）**

```java
SearchParam search = SearchParam.newBuilder()
    .withCollectionName("faq_knowledge")
    .withPartitionNames(List.of(query.getProductLine()))   // 分区过滤，最快
    .withExpr("array_contains(models, \"HD-310\")")        // 标量过滤，可叠加
    .withMetricType(MetricType.COSINE)
    .withTopK(20)
    .withVectors(List.of(symptomVec))
    .withVectorFieldName("embedding")
    .withParams("{\"ef\":64}")
    .withOutFields(List.of("question","answer","category","models","source"))
    .build();
```

**路B：型号/错误码精确命中（无向量参与，专治精确信息）**

```java
QueryParam exact = QueryParam.newBuilder()
    .withCollectionName("faq_knowledge")
    .withExpr("array_contains(error_codes, \"未授权\") " +
              "|| array_contains(models, \"HD-310\")")
    .withOutFields(List.of("question","answer","category"))
    .build();
```

**路C（可选）**：Milvus 2.5+ 支持 BM25 全文函数，可作为稀疏向量参与混合检索（`hybridSearch` 内置 RRF reranker）。

### 4.3 第③步：RRF 融合

```java
// 倒数排名融合：不依赖各路分数量纲一致，k=60
public List<Hit> rrfFuse(Map<String, List<Hit>> routes, int k) {
    Map<String, Double> scores = new HashMap<>();
    routes.values().forEach(list -> {
        for (int i = 0; i < list.size(); i++) {
            Hit h = list.get(i);
            scores.merge(h.getId(), 1.0 / (k + i + 1), Double::sum);
        }
    });
    return scores.entrySet().stream()
        .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
        .map(e -> byId.get(e.getKey()))
        .limit(10)
        .collect(Collectors.toList());
}
```

### 4.4 第④步：重排

候选 ≤10 条时，把"用户问题 + 候选问题"交给 LLM 或 Cross-Encoder 重排，选出真正最相关的一条。**向量相似度只负责召回，重排负责精度**——这一步对 FAQ 场景提升最明显。

### 4.5 第⑤步：三级降级链

过滤条件越严越可能无结果，逐级放宽：

| 级别 | 过滤条件 | 触发条件 |
|---|---|---|
| L1 | 分区 + 型号/错误码 + 向量 | 默认 |
| L2 | 仅分区 + 向量（去掉型号） | L1 无结果或相似度 < 0.55 |
| L3 | 全库向量检索（去掉分区） | L2 仍无结果 |

每级都带回阈值检查，全部落空才返回"未找到"。

### 4.6 检索封装（知识库 Tool 核心）

```java
public class FaqKnowledgeTool {
    private final MilvusServiceClient client;
    private final EmbeddingService embedder;
    private final QueryUnderstander understander;
    private final Reranker reranker;

    /** 供 Agent 调用：传入用户问题，返回最匹配的问答对 */
    public FaqResult query(String userQuestion) {
        // ① 查询理解
        FaqQuery q = understander.extract(userQuestion);
        List<Float> symptomVec = embedder.embed(q.getSymptom());

        // ②③ 三级降级 + 多路召回融合
        List<Hit> candidates = recallWithFallback(q, symptomVec);
        if (candidates.isEmpty()) return FaqResult.notFound();

        // ④ 重排
        Hit best = reranker.rerank(userQuestion, candidates).get(0);

        // ⑤ 阈值兜底
        if (best.getScore() < 0.55f) return FaqResult.notFound();

        return new FaqResult(best.getQuestion(), best.getAnswer(),
                             best.getSource(), best.getScore());
    }
}
```

**返回结构**：`{matched_question, answer, source, similarity}`；未命中返回明确的"未找到"标记，供上层 Agent 决定兜底话术。

---

## 5. 接入 Agent 体系

- `FaqKnowledgeTool` 注册为 `faq-knowledge-search` Skill 的 tool；
- Skill 定义示例（配置驱动）：

```yaml
name: faq-knowledge-search
description: 当用户咨询产品故障、报错、授权、操作问题时使用，从知识库检索对应FAQ
tools: [faq_search]
instruction: |
  1. 先做查询理解，提取产品线、型号、错误码、症状
  2. 必须走三级降级链，不允许跳过
  3. 未命中时如实说明未找到对应方案，不要编造
  4. 返回结果需附带来源文档，便于溯源
```

- 多意图场景下，每个涉及产品问题的子任务各自走一遍完整检索链路，互不干扰。

---

## 6. 工程结构与实施顺序

### 6.1 建议包结构

```
faq-knowledge
├── ingest/                    # 入库管道
│   ├── TikaDocReader.java
│   ├── parser/                # 4 个格式解析器（策略模式）
│   ├── FaqFieldExtractor.java
│   └── MilvusIngestService.java
├── search/                    # 检索链路
│   ├── QueryUnderstander.java
│   ├── FaqKnowledgeTool.java
│   ├── RrfFuser.java
│   └── Reranker.java
├── milvus/                    # Collection 初始化与客户端
│   └── CollectionInitializer.java
└── embedding/
    └── EmbeddingService.java
```

### 6.2 实施顺序

1. **建库**：Collection + 分区 + 双索引初始化；
2. **入库管道**：Tika 解析 → 4 个解析器 → 抽取 → 写入，跑通冒烟测试；
3. **检索链路**：查询理解 → 多路召回 → 融合重排 → 降级链；
4. **Tool 封装**：接入 Agent 调用协议；
5. **调优**：阈值、重排模型、分区过滤命中率。

---

## 7. 环境要求与注意事项

| 项 | 要求 |
|---|---|
| Milvus 版本 | 2.4+（分区、数组、倒排索引、标量过滤）；推荐 2.5+（原生 BM25 混合检索，可省自写融合代码） |
| Milvus Java SDK | 2.4.x |
| Tika | 2.9.x |
| JDK | 11+ |
| Embedding 维度 | 需与 Collection `dimension` 严格一致，换模型需重建 Collection |

**注意事项：**

- 入库质量瓶颈在问答对切分而非 Tika 解析，首跑必须人工核对"切分条数 + 未匹配行"；
- 文档更新时按 `source` 删除旧记录重灌，避免脏数据；
- 检索不要跳过降级链：过滤条件过严时宁可放宽，也不要直接返回空；
- "未找到"必须如实返回，禁止用低相似度结果凑数。
