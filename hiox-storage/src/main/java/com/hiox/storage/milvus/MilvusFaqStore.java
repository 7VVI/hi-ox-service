package com.hiox.storage.milvus;

import com.hiox.rag.faq.FaqEntry;
import com.hiox.model.embed.EmbeddingClient;
import com.hiox.storage.vector.FaqFilter;
import com.hiox.storage.vector.VectorFaqStore;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.ConnectParam;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.collection.CreateCollectionParam;
import io.milvus.param.collection.DescribeCollectionParam;
import io.milvus.param.collection.FieldType;
import io.milvus.param.collection.FlushParam;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.dml.InsertParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.param.index.CreateIndexParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Milvus FAQ 知识库存储（faq_knowledge 集合，设计见 docs/Milvus_FAQ知识库完整方案设计.md）：
 * <ul>
 *   <li>只对 question 向量化（"按问题匹配问题"）；</li>
 *   <li>product_line 分区物理隔离；models/error_codes/keywords 数组字段留作标量过滤；</li>
 *   <li>HNSW + COSINE 向量索引，标量字段倒排索引；</li>
 *   <li>连接懒加载；未开启鉴权时 username/password 留空即可。</li>
 * </ul>
 */
public final class MilvusFaqStore implements VectorFaqStore {

    private static final Logger log = LoggerFactory.getLogger(MilvusFaqStore.class);

    public static final String COLLECTION = "faq_knowledge";
    public static final List<String> PARTITIONS =
            List.of("RTK", "MARINE", "THREE_D", "TOTAL_STATION");

    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int dim;
    private final EmbeddingClient embedding;   // null = 未配置嵌入服务
    private final String collection;
    private volatile MilvusServiceClient client;
    /** 集合/分区/索引已就绪标志：ensureCollection 进程内只跑一次。 */
    private volatile boolean ready;

    public MilvusFaqStore(String host, int port, String username, String password,
                          int dim, EmbeddingClient embedding) {
        this(host, port, username, password, dim, embedding, COLLECTION);
    }

    /** collection 可覆盖（冒烟/隔离测试用独立集合）。 */
    public MilvusFaqStore(String host, int port, String username, String password,
                          int dim, EmbeddingClient embedding, String collection) {
        this.host = host;
        this.port = port;
        this.username = username;
        this.password = password;
        this.dim = dim;
        this.embedding = embedding;
        this.collection = collection;
    }

    /** 实现类型标识。 */
    @Override
    public String type() { return "milvus"; }

    /** host 与嵌入服务均已配置才可用。 */
    @Override
    public boolean available() {
        return host != null && !host.isBlank() && embedding != null;
    }

    private synchronized MilvusServiceClient client() {
        if (client == null) {
            var builder = ConnectParam.newBuilder()
                    .withHost(host)
                    .withPort(port);
            if (username != null && !username.isBlank()) {
                builder.withAuthorization(username, password == null ? "" : password);
            }
            client = new MilvusServiceClient(builder.build());
            log.info("[milvus] connected {}:{}", host, port);
        }
        return client;
    }

    /**
     * 幂等初始化：建集合（缺字段时按 dim 建全量 schema）→ 4 个产品线分区 →
     * 向量/标量双索引 → 加载进内存。已存在时只补索引缺失的容错由 SDK 幂等覆盖。
     */
    @Override
    public synchronized void ensureCollection() {
        if (ready) {
            return; // 进程内只初始化一次，避免重复 DDL/描述请求撞服务端限流
        }
        String name = collection;
        Boolean exists = client().hasCollection(
                io.milvus.param.collection.HasCollectionParam.newBuilder()
                        .withCollectionName(name).build()).getData();
        if (!exists) {
            createCollectionWithSchema();
        } else {
            upgradeForEnabledIfNeeded();
        }

        // 存量库平滑加分区/索引（SDK 幂等：已存在时报错被忽略）
        for (String p : PARTITIONS) {
            client().createPartition(io.milvus.param.partition.CreatePartitionParam.newBuilder()
                    .withCollectionName(name).withPartitionName(p).build());
        }
        createIndexIfMissing(name, "embedding",
                IndexType.HNSW, MetricType.COSINE, "{\"M\":16,\"efConstruction\":200}");
        for (String f : List.of("product_line", "category", "problem_type",
                "models", "error_codes", "keywords")) {
            createIndexIfMissing(name, f, IndexType.INVERTED, null, "");
        }
        var load = client().loadCollection(io.milvus.param.collection.LoadCollectionParam.newBuilder()
                .withCollectionName(name).build());
        check(load, "loadCollection");
        ready = true;
    }

    /** 按 dim 建全量 schema（含 enabled 启停字段）。 */
    private void createCollectionWithSchema() {
        FieldType id = FieldType.newBuilder().withName("id")
                .withDataType(io.milvus.grpc.DataType.Int64)
                .withPrimaryKey(true).withAutoID(true).build();
        FieldType question = FieldType.newBuilder().withName("question")
                .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(1024).build();
        FieldType answer = FieldType.newBuilder().withName("answer")
                .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(8192).build();
        FieldType line = FieldType.newBuilder().withName("product_line")
                .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(64).build();
        FieldType category = FieldType.newBuilder().withName("category")
                .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(256).build();
        FieldType type = FieldType.newBuilder().withName("problem_type")
                .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(64).build();
        FieldType enabled = FieldType.newBuilder().withName("enabled")
                .withDataType(io.milvus.grpc.DataType.Int64).build();
        FieldType models = FieldType.newBuilder().withName("models")
                .withDataType(io.milvus.grpc.DataType.Array).withElementType(io.milvus.grpc.DataType.VarChar)
                .withMaxCapacity(20).withMaxLength(64).build();
        FieldType codes = FieldType.newBuilder().withName("error_codes")
                .withDataType(io.milvus.grpc.DataType.Array).withElementType(io.milvus.grpc.DataType.VarChar)
                .withMaxCapacity(20).withMaxLength(64).build();
        FieldType kws = FieldType.newBuilder().withName("keywords")
                .withDataType(io.milvus.grpc.DataType.Array).withElementType(io.milvus.grpc.DataType.VarChar)
                .withMaxCapacity(20).withMaxLength(64).build();
        FieldType source = FieldType.newBuilder().withName("source")
                .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(256).build();
        FieldType vec = FieldType.newBuilder().withName("embedding")
                .withDataType(io.milvus.grpc.DataType.FloatVector).withDimension(dim).build();

        var r = client().createCollection(CreateCollectionParam.newBuilder()
                .withCollectionName(collection)
                .withFieldTypes(List.of(id, question, answer, line, category, type,
                        models, codes, kws, source, enabled, vec))
                .build());
        check(r, "createCollection");
        log.info("[milvus] collection {} created (dim={})", collection, dim);
    }

    /**
     * 存量集合平滑升级到 enabled 字段（旧集合无该字段）：Milvus 不支持加字段，
     * 只能删集合重建——schema 由本类幂等重建（分区/索引/加载），旧数据随之丢失。
     */
    private void upgradeForEnabledIfNeeded() {
        try {
            var desc = client().describeCollection(DescribeCollectionParam.newBuilder()
                    .withCollectionName(collection).build());
            boolean hasEnabled = desc.getStatus() == R.Status.Success.getCode()
                    && desc.getData().getSchema().getFieldsList().stream()
                            .anyMatch(f -> "enabled".equals(f.getName()));
            if (hasEnabled) {
                return;
            }
            log.warn("[milvus] 集合 {} 缺少 enabled 字段，重建集合以启用 FAQ 启停能力（旧数据将丢失）", collection);
            var drop = client().dropCollection(io.milvus.param.collection.DropCollectionParam.newBuilder()
                    .withCollectionName(collection).build());
            check(drop, "dropCollection(upgrade)");
            Boolean exists = client().hasCollection(
                    io.milvus.param.collection.HasCollectionParam.newBuilder()
                            .withCollectionName(collection).build()).getData();
            if (Boolean.TRUE.equals(exists)) {
                throw new IllegalStateException("升级重建失败：集合仍存在");
            }
            // 回到创建分支：重建 schema（含 enabled）+ 分区 + 索引 + 加载
            createCollectionWithSchema();
        } catch (Exception e) {
            log.warn("[milvus] enabled 字段升级失败（本次跳过，仍按旧 schema 使用）: {}", e.toString());
        }
    }

    private void createIndexIfMissing(String collection, String field,
                                      IndexType type, MetricType metric, String extra) {
        // 幂等：字段已有索引则跳过（重复 createIndex 会被服务端拒绝）
        var desc = client().describeIndex(io.milvus.param.index.DescribeIndexParam.newBuilder()
                .withCollectionName(collection).build());
        boolean exists = desc.getStatus() == R.Status.Success.getCode()
                && desc.getData().getIndexDescriptionsList().stream()
                        .anyMatch(d -> field.equals(d.getFieldName()));
        if (exists) {
            return;
        }
        var b = CreateIndexParam.newBuilder()
                .withCollectionName(collection).withFieldName(field)
                .withIndexType(type);
        if (metric != null) {
            b.withMetricType(metric);
        }
        // extraParam 必须是合法 JSON：空参数直接不下发（空串会导致服务端
        // "unexpected end of JSON input"）
        if (extra != null && !extra.isBlank()) {
            b.withExtraParam(extra);
        }
        var r = client().createIndex(b.build());
        check(r, "createIndex " + field);
    }

    /** 幂等灌入一个来源文档：按 source 删旧 → 分区批量插入 → flush（受控重试）。
     *  该共享网关只读已落盘数据且对 flush 限流（rate=0.1/s），不 flush 数据不可见。 */
    @Override
    public int ingest(String source, List<FaqEntry> entries) {
        if (!available()) {
            throw new IllegalStateException("Milvus/Embedding 未配置，无法灌入 FAQ");
        }
        ensureCollection();
        var del = client().delete(io.milvus.param.dml.DeleteParam.newBuilder()
                .withCollectionName(collection)
                .withExpr("source == \"" + escape(source) + "\"").build());
        check(del, "deleteBySource");

        // 分区批量插入：只对 question 向量化；列式字段（InsertParam.Field）
        for (String partition : PARTITIONS) {
            List<FaqEntry> partitionEntries = entries.stream()
                    .filter(e -> partition.equals(e.getProductLine())).toList();
            if (partitionEntries.isEmpty()) {
                continue;
            }

            // 向量化：只对 question，批量取回
            List<String> questions = partitionEntries.stream()
                    .map(FaqEntry::getQuestion).toList();
            List<float[]> vectors = new ArrayList<>();
            for (int i = 0; i < questions.size(); i += 16) {
                vectors.addAll(embedding.embedBatch(
                        questions.subList(i, Math.min(i + 16, questions.size()))));
            }

            int n = partitionEntries.size();
            var questionCol = new ArrayList<Object>(n);
            var answerCol = new ArrayList<Object>(n);
            var lineCol = new ArrayList<Object>(n);
            var categoryCol = new ArrayList<Object>(n);
            var typeCol = new ArrayList<Object>(n);
            var modelsCol = new ArrayList<Object>(n);
            var codesCol = new ArrayList<Object>(n);
            var kwsCol = new ArrayList<Object>(n);
            var sourceCol = new ArrayList<Object>(n);
            var embeddingCol = new ArrayList<Object>(n);

            for (int i = 0; i < n; i++) {
                FaqEntry e = partitionEntries.get(i);
                questionCol.add(e.getQuestion());
                answerCol.add(e.getAnswer());
                lineCol.add(e.getProductLine());
                categoryCol.add(e.getCategory());
                typeCol.add(e.getProblemType());
                modelsCol.add(e.getModels());
                codesCol.add(e.getErrorCodes());
                kwsCol.add(e.getKeywords());
                sourceCol.add(e.getSource());
                embeddingCol.add(toFloats(vectors.get(i)));
            }

            for (int from = 0; from < n; from += 100) {
                int to = Math.min(from + 100, n);
                var r = client().insert(InsertParam.newBuilder()
                        .withCollectionName(collection)
                        .withPartitionName(partition)
                        .withFields(List.of(
                                new InsertParam.Field("question", questionCol.subList(from, to)),
                                new InsertParam.Field("answer", answerCol.subList(from, to)),
                                new InsertParam.Field("product_line", lineCol.subList(from, to)),
                                new InsertParam.Field("category", categoryCol.subList(from, to)),
                                new InsertParam.Field("problem_type", typeCol.subList(from, to)),
                                new InsertParam.Field("models", modelsCol.subList(from, to)),
                                new InsertParam.Field("error_codes", codesCol.subList(from, to)),
                                new InsertParam.Field("keywords", kwsCol.subList(from, to)),
                                new InsertParam.Field("source", sourceCol.subList(from, to)),
                                new InsertParam.Field("embedding", embeddingCol.subList(from, to))))
                        .build());
                check(r, "insert");
            }
        }
        // 该共享网关只读已落盘（sealed）数据，flush 被限流时数据不可见——
        // 受控重试：间隔 6s 跨过 10s 限流窗口，约 20s 内成功
        flushWithRetry();
        return entries.size();
    }

    /** flush + 受控重试：最多 4 次、间隔 6s；全部失败仅告警（数据将由后台自动 flush 兜底）。 */
    private void flushWithRetry() {
        for (int i = 1; i <= 4; i++) {
            var r = client().flush(io.milvus.param.collection.FlushParam.newBuilder()
                    .withCollectionNames(List.of(collection)).build());
            if (r.getStatus() == R.Status.Success.getCode()) {
                log.info("[milvus] flush ok (第 {} 次)", i);
                return;
            }
            log.warn("[milvus] flush 第 {} 次失败: {}", i, r.getMessage());
            try {
                Thread.sleep(6000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.warn("[milvus] flush 多次失败，数据将由后台自动 flush 兜底");
    }

    /** 尽力而为的手动 flush：服务端限流极严（0.1/s），失败只告警不抛——
     *  Milvus 后台会自动 flush，数据照常可检索。整个灌库流程最多调用一次。 */
    @Override
    public void flushBestEffort() {
        try {
            var r = client().flush(io.milvus.param.collection.FlushParam.newBuilder()
                    .withCollectionNames(List.of(collection)).build());
            if (r.getStatus() != R.Status.Success.getCode()) {
                log.warn("[milvus] flush rejected (数据将由后台自动 flush): {}", r.getMessage());
            }
        } catch (Exception e) {
            log.warn("[milvus] flush failed (数据将由后台自动 flush): {}", e.toString());
        }
    }

    /**
     * 向量检索：query 向量化后在全部分区内取 topK（COSINE 相似度，越大越相关）。
     *
     * @return 命中的问答对（score 为 0~1 归一后的相似度），失败返回空列表
     */
    @Override
    public List<VectorFaqStore.FaqHit> search(String query, int topK, long budgetMs) {
        if (!available()) {
            return List.of();
        }
        List<Float> vec = toFloats(embedding.embedBatch(List.of(query)).get(0));
        var searchParam = SearchParam.newBuilder()
                .withCollectionName(collection)
                .withMetricType(MetricType.COSINE)
                .withConsistencyLevel(io.milvus.common.clientenum.ConsistencyLevelEnum.STRONG)
                .withOutFields(List.of("question", "answer", "category", "source"))
                .withExpr("enabled == 1")  // 检索只命中启用的问答
                .withVectors(List.of(vec))
                .withVectorFieldName("embedding")
                .withTopK(topK)
                .withParams("{\"ef\":64}")
                .build();
        var resp = client().search(searchParam);
        check(resp, "search");
        var wrapper = new io.milvus.response.SearchResultsWrapper(resp.getData().getResults());
        List<VectorFaqStore.FaqHit> out = new ArrayList<>();
        for (var row : wrapper.getRowRecords()) {
            float cosine = row.get("distance") instanceof Number n ? n.floatValue() : 0f;
            String question = String.valueOf(row.get("question"));
            String answer = row.get("answer") == null ? "" : String.valueOf(row.get("answer"));
            String source = row.get("source") == null ? "" : String.valueOf(row.get("source"));
            out.add(new VectorFaqStore.FaqHit(question, answer, source, category(row), normalized(cosine)));
        }
        log.info("[milvus] search '{}' → {} rows (raw keys={})", query, out.size(),
                wrapper.getRowRecords().isEmpty() ? "无" : "有");
        return out;
    }

    /** 集合字段描述（诊断用，含维度参数）；集合不存在返回提示文本。 */
    @Override
    public String describe() {
        var r = client().describeCollection(DescribeCollectionParam.newBuilder()
                .withCollectionName(collection).build());
        if (r.getStatus() != R.Status.Success.getCode()) {
            return "不可用: " + r.getMessage();
        }
        var fields = r.getData().getSchema().getFieldsList().stream()
                .map(f -> {
                    var params = new StringBuilder();
                    f.getTypeParamsList().forEach(p ->
                            params.append(p.getKey()).append('=').append(p.getValue()).append(' '));
                    return f.getName() + "(" + f.getDataType() + " " + params + ")";
                })
                .toList();
        return collection + " fields=" + fields;
    }

    /** 删除集合（冒烟测试清理用）。 */
    public synchronized void drop() {
        var r = client().dropCollection(io.milvus.param.collection.DropCollectionParam.newBuilder()
                .withCollectionName(collection).build());
        check(r, "dropCollection");
        ready = false;
    }

    /** 集合存在则删除（幂等；冒烟测试开头清理用）。 */
    public synchronized void dropIfExists() {
        Boolean exists = client().hasCollection(
                io.milvus.param.collection.HasCollectionParam.newBuilder()
                        .withCollectionName(collection).build()).getData();
        if (Boolean.TRUE.equals(exists)) {
            drop();
        }
    }

    /** 问答对数量（运维/对账用）；失败返回 -1。 */
    @Override
    public long count() {
        try {
            var resp = client().query(io.milvus.param.dml.QueryParam.newBuilder()
                    .withCollectionName(collection)
                    .withExpr("")
                    .withOutFields(List.of("count(*)"))
                    .build());
            var rows = new io.milvus.response.QueryResultsWrapper(resp.getData())
                    .getRowRecords();
            return rows.isEmpty() ? 0
                    : ((Number) rows.get(0).get("count(*)")).longValue();
        } catch (Exception e) {
            log.warn("[milvus] count failed: {}", e.toString());
            return -1;
        }
    }

    // ------------------------------------------------------------- 后台管理

    /** FaqFilter → Milvus 过滤表达式（textLike 的 or 组合加括号避免与其他条件粘连）。 */
    private static String toExpr(FaqFilter f) {
        if (f == null) {
            return "";
        }
        var parts = new ArrayList<String>();
        if (f.id() != null) {
            parts.add("id == " + f.id());
        }
        if (f.ids() != null && !f.ids().isEmpty()) {
            parts.add("id in [" + f.ids().stream().map(String::valueOf)
                    .collect(Collectors.joining(", ")) + "]");
        }
        if (f.sourceEquals() != null && !f.sourceEquals().isBlank()) {
            parts.add("source == '" + escape(f.sourceEquals()) + "'");
        }
        if (f.questionEquals() != null && !f.questionEquals().isBlank()) {
            parts.add("question == '" + escape(f.questionEquals()) + "'");
        }
        if (f.textLike() != null && !f.textLike().isBlank()) {
            String like = "%" + escape(f.textLike()) + "%";
            parts.add("(question like \"" + like + "\" or answer like \"" + like + "\")");
        }
        return String.join(" and ", parts);
    }

    /**
     * 后台管理：按类型化过滤列出问答条目。空过滤 = 全量扫描（与 {@link #count()} 同语义）。
     *
     * @return 条目列表（id 倒序 = 最新在前，最多 limit 条）；失败返回空列表
     */
    @Override
    public List<VectorFaqStore.FaqRow> listEntries(FaqFilter filter, int limit) {
        if (!available()) {
            return List.of();
        }
        String expr = toExpr(filter);
        try {
            ensureCollection();
            var resp = client().query(io.milvus.param.dml.QueryParam.newBuilder()
                    .withCollectionName(collection)
                    .withExpr(expr)
                    .withOutFields(List.of("id", "question", "answer", "source",
                            "category", "product_line", "problem_type", "enabled"))
                    .withLimit((long) Math.max(1, limit))
                    .build());
            check(resp, "query");
            var rows = new io.milvus.response.QueryResultsWrapper(resp.getData()).getRowRecords();
            return rows.stream()
                    .map(r -> new VectorFaqStore.FaqRow(
                            r.get("id") instanceof Number n ? n.longValue() : -1L,
                            String.valueOf(r.get("question")),
                            r.get("answer") == null ? "" : String.valueOf(r.get("answer")),
                            r.get("source") == null ? "" : String.valueOf(r.get("source")),
                            r.get("category") == null ? "" : String.valueOf(r.get("category")),
                            r.get("product_line") == null ? "" : String.valueOf(r.get("product_line")),
                            r.get("problem_type") == null ? "" : String.valueOf(r.get("problem_type")),
                            r.get("enabled") instanceof Number en ? en.longValue() != 0 : true))
                    // 自增 id 单调递增 = 创建时间序；倒序 = 最新问答在前
                    .sorted(java.util.Comparator.comparingLong(VectorFaqStore.FaqRow::id).reversed())
                    .toList();
        } catch (Exception e) {
            log.warn("[milvus] listEntries failed (expr={}): {}", expr, e.toString());
            return List.of();
        }
    }

    /**
     * 后台管理：按类型化过滤删除。
     * 删除后以 STRONG 一致性复查残留数量，未生效则重试一次，再失败抛异常——
     * 避免 Milvus 删除静默失效造成"提示成功但数据还在"。
     */
    @Override
    public long delete(FaqFilter filter) {
        String expr = toExpr(filter);
        try {
            ensureCollection();
            var r = client().delete(io.milvus.param.dml.DeleteParam.newBuilder()
                    .withCollectionName(collection)
                    .withExpr(expr).build());
            check(r, "deleteByExpr");
            if (countMatching(expr) > 0) {
                log.warn("[milvus] delete 后仍有残留 (expr={})，重试一次", expr);
                client().delete(io.milvus.param.dml.DeleteParam.newBuilder()
                        .withCollectionName(collection)
                        .withExpr(expr).build());
                Thread.sleep(300);
                if (countMatching(expr) > 0) {
                    throw new IllegalStateException("删除未生效(expr=" + expr + ")");
                }
            }
            return 1; // SDK 未回传删除计数，成功即按已删除处理
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        } catch (Exception e) {
            log.warn("[milvus] delete failed (expr={}): {}", expr, e.toString());
            return -1;
        }
    }

    /** STRONG 一致性下统计匹配 expr 的条目数（删除生效性复查用）。 */
    private long countMatching(String expr) {
        var resp = client().query(io.milvus.param.dml.QueryParam.newBuilder()
                .withCollectionName(collection)
                .withConsistencyLevel(io.milvus.common.clientenum.ConsistencyLevelEnum.STRONG)
                .withExpr(expr == null || expr.isBlank() ? "" : expr)
                .withOutFields(List.of("count(*)"))
                .build());
        var rows = new io.milvus.response.QueryResultsWrapper(resp.getData())
                .getRowRecords();
        return rows.isEmpty() ? 0
                : ((Number) rows.get(0).get("count(*)")).longValue();
    }

    /**
     * 后台管理：单条插入（不做删除，调用方需先按 id 或 source+question 自行删旧）。
     * 只对 question 向量化；插入其产品线分区；默认启用。
     *
     * @return Milvus 自增主键 id（未取回时返回 -1）
     */
    public long insertEntry(FaqEntry entry) {
        return insertEntry(entry, true);
    }

    /** 带启停状态的单条插入（enabled=false = 检索与列表可见但被过滤）。 */
    @Override
    public long insertEntry(FaqEntry entry, boolean enabled) {
        if (!available()) {
            throw new IllegalStateException("Milvus/Embedding 未配置，无法写入 FAQ");
        }
        ensureCollection();
        String partition = PARTITIONS.contains(entry.getProductLine())
                ? entry.getProductLine() : PARTITIONS.get(0);
        float[] vec = embedding.embedBatch(List.of(entry.getQuestion())).get(0);

        // 字段一律空安全兜底：Milvus SDK 对 null 字符串字段做 String.length() 会抛 NPE，
        // 手工新建（未经 FaqFieldExtractor.enrich 补齐）的条目列表字段可能为 null
        String question = s0(entry.getQuestion());
        String answer = s0(entry.getAnswer());
        String productLine = s0(entry.getProductLine());
        String category = s0(entry.getCategory());
        String problemType = s0(entry.getProblemType());
        String source = s0(entry.getSource());
        List<String> models = entry.getModels() == null ? List.of() : entry.getModels();
        List<String> errorCodes = entry.getErrorCodes() == null ? List.of() : entry.getErrorCodes();
        List<String> keywords = entry.getKeywords() == null ? List.of() : entry.getKeywords();

        if (log.isDebugEnabled()) {
            log.debug("[faq-insertEntry] q={} a={} pl={} cat={} pt={} src={} models={} err={} kw={} vecLen={}",
                    question, answer, productLine, category, problemType, source,
                    models.size(), errorCodes.size(), keywords.size(), vec == null ? -1 : vec.length);
        }

        var r = client().insert(InsertParam.newBuilder()
                .withCollectionName(collection)
                .withPartitionName(partition)
                .withFields(List.of(
                        new InsertParam.Field("question", List.of(question)),
                        new InsertParam.Field("answer", List.of(answer)),
                        new InsertParam.Field("product_line", List.of(productLine)),
                        new InsertParam.Field("category", List.of(category)),
                        new InsertParam.Field("problem_type", List.of(problemType)),
                        new InsertParam.Field("enabled", List.of(enabled ? 1L : 0L)),
                        // Array<VarChar> 列：单行值应传 List<String>（包成行维度 List.of(原始List)），
                        // 传 JsonArray 对象会让服务端按 null 处理抛 NPE
                        new InsertParam.Field("models", List.of(models)),
                        new InsertParam.Field("error_codes", List.of(errorCodes)),
                        new InsertParam.Field("keywords", List.of(keywords)),
                        new InsertParam.Field("source", List.of(source)),
                        new InsertParam.Field("embedding", List.of(toFloats(vec)))))
                .build());
        check(r, "insertEntry");
        flushBestEffort();
        long generated = -1L;
        try {
            var wrapper = new io.milvus.response.MutationResultWrapper(r.getData());
            var ids = wrapper.getLongIDs();
            if (ids != null && !ids.isEmpty()) {
                generated = ids.get(0);
            }
        } catch (Exception idWarn) {
            log.debug("[milvus] insertEntry 未取回自增 id: {}", idWarn.toString());
        }
        return generated;
    }

    private static String s0(String s) {
        return s == null ? "" : s;
    }

    /** source/question 的 Milvus 表达式字面量转义（Console 层拼接表达式已废弃，测试兼容保留）。 */
    public static String escapeExpr(String s) {
        return escape(s);
    }

    /** COSINE 相似度(-1~1) → 0~1 归一，供统一阈值判定。 */
    private static float normalized(float cosine) {
        return Math.max(0f, Math.min(1f, (cosine + 1f) / 2f));
    }

    private static String category(io.milvus.response.QueryResultsWrapper.RowRecord row) {
        return row.get("category") == null ? "" : String.valueOf(row.get("category"));
    }

    private static com.google.gson.JsonArray toJsonArray(List<String> list) {
        var arr = new com.google.gson.JsonArray();
        list.forEach(arr::add);
        return arr;
    }

    private static List<Float> toFloats(float[] vec) {
        var out = new ArrayList<Float>(vec.length);
        for (float v : vec) {
            out.add(v);
        }
        return out;
    }

    private static void check(R<?> r, String op) {
        if (r.getStatus() != R.Status.Success.getCode()) {
            throw new IllegalStateException(op + " failed: " + r.getMessage());
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}