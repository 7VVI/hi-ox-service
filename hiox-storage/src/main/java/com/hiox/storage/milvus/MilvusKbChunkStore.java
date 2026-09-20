package com.hiox.storage.milvus;

import com.hiox.model.embed.EmbeddingClient;
import com.hiox.rag.Chunk;
import com.hiox.storage.vector.VectorKbChunkStore;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.ConnectParam;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.collection.CreateCollectionParam;
import io.milvus.param.collection.FieldType;
import io.milvus.param.collection.FlushParam;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.dml.DeleteParam;
import io.milvus.param.dml.InsertParam;
import io.milvus.param.dml.QueryParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.param.index.CreateIndexParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Milvus KB 分块向量存储（kb_knowledge 集合）：
 * 文档摄取时对分块正文向量化写入，为知识库提供语义检索路（与 MySQL FULLTEXT 关键词路互补）。
 *
 * <ul>
 *   <li>只对 content 向量化；doc_id 标量倒排索引支持按文档删旧（整文档重摄取语义）；</li>
 *   <li>MySQL（kb_chunk 表）是文本事实源，本集合是可随时重建的向量镜像；</li>
 *   <li>HNSW + COSINE 向量索引；连接懒加载，未开启鉴权时 username/password 留空。</li>
 * </ul>
 */
public final class MilvusKbChunkStore implements VectorKbChunkStore {

    private static final Logger log = LoggerFactory.getLogger(MilvusKbChunkStore.class);

    public static final String COLLECTION = "kb_knowledge";
    /** Milvus VarChar 按 UTF-8 计长，分块正文截断保险（Chunker max 900 字符，正常远小于此）。 */
    private static final int MAX_CONTENT_CHARS = 8000;

    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int dim;
    private final EmbeddingClient embedding;   // null = 未配置嵌入服务
    private final String collection;
    private volatile MilvusServiceClient client;
    /** 集合/索引已就绪标志：ensureCollection 进程内只跑一次。 */
    private volatile boolean ready;

    public MilvusKbChunkStore(String host, int port, String username, String password,
                              int dim, EmbeddingClient embedding) {
        this(host, port, username, password, dim, embedding, COLLECTION);
    }

    /** collection 可覆盖（冒烟/隔离测试用独立集合）。 */
    public MilvusKbChunkStore(String host, int port, String username, String password,
                              int dim, EmbeddingClient embedding, String collection) {
        this.host = host;
        this.port = port;
        this.username = username;
        this.password = password;
        this.dim = dim;
        this.embedding = embedding;
        this.collection = collection;
    }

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
            log.info("[milvus-kb] connected {}:{}", host, port);
        }
        return client;
    }

    /** 幂等初始化：建集合 → doc_id 倒排索引 + HNSW 向量索引 → 加载进内存。 */
    public synchronized void ensureCollection() {
        if (ready) {
            return; // 进程内只初始化一次，避免重复 DDL 请求撞服务端限流
        }
        Boolean exists = client().hasCollection(
                io.milvus.param.collection.HasCollectionParam.newBuilder()
                        .withCollectionName(collection).build()).getData();
        if (!exists) {
            FieldType id = FieldType.newBuilder().withName("id")
                    .withDataType(io.milvus.grpc.DataType.Int64)
                    .withPrimaryKey(true).withAutoID(true).build();
            FieldType docId = FieldType.newBuilder().withName("doc_id")
                    .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(64).build();
            FieldType title = FieldType.newBuilder().withName("title")
                    .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(512).build();
            FieldType pageNo = FieldType.newBuilder().withName("page_no")
                    .withDataType(io.milvus.grpc.DataType.Int64).build();
            FieldType content = FieldType.newBuilder().withName("content")
                    .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(8192).build();
            FieldType vec = FieldType.newBuilder().withName("embedding")
                    .withDataType(io.milvus.grpc.DataType.FloatVector).withDimension(dim).build();

            var r = client().createCollection(CreateCollectionParam.newBuilder()
                    .withCollectionName(collection)
                    .withFieldTypes(List.of(id, docId, title, pageNo, content, vec))
                    .build());
            check(r, "createCollection");
            log.info("[milvus-kb] collection {} created (dim={})", collection, dim);
        }
        createIndexIfMissing(collection, "embedding",
                IndexType.HNSW, MetricType.COSINE, "{\"M\":16,\"efConstruction\":200}");
        createIndexIfMissing(collection, "doc_id", IndexType.INVERTED, null, "");
        var load = client().loadCollection(LoadCollectionParam.newBuilder()
                .withCollectionName(collection).build());
        check(load, "loadCollection");
        ready = true;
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
        // extraParam 必须是合法 JSON：空参数直接不下发（空串会导致服务端 JSON 解析报错）
        if (extra != null && !extra.isBlank()) {
            b.withExtraParam(extra);
        }
        var r = client().createIndex(b.build());
        check(r, "createIndex " + field);
    }

    /**
     * 幂等镜像一个文档的全部分块：按 doc_id 删旧 → content 向量化 → 批量插入 → flush（受控重试）。
     * 未配置/失败仅告警不抛出 —— MySQL 是事实源，向量镜像允许暂时落后。
     */
    public void replaceDocument(String docId, List<Chunk> chunkList) {
        replaceDocument(docId, chunkList, null);
    }

    /** 带向量模型的重摄取写入（embedding 为 null 时用默认向量模型）。 */
    @Override
    public void replaceDocument(String docId, List<Chunk> chunkList, EmbeddingClient embed) {
        if (!available()) {
            if (chunkList != null && !chunkList.isEmpty()) {
                log.warn("[milvus-kb] Milvus/Embedding 未配置，跳过知识块向量镜像 docId={}", docId);
            }
            return;
        }
        try {
            ensureCollection();
            deleteByDoc(docId);
            if (chunkList != null && !chunkList.isEmpty()) {
                insertChunks(chunkList, embed == null ? embedding : embed);
                flushWithRetry();
            }
        } catch (Exception e) {
            log.warn("[milvus-kb] mirror replaceDocument {} failed (向量镜像暂时落后): {}",
                    docId, e.toString());
        }
    }

    /** 按文档删除向量镜像；失败仅告警。 */
    @Override
    public void remove(String docId) {
        if (!available()) {
            return;
        }
        try {
            ensureCollection();
            deleteByDoc(docId);
        } catch (Exception e) {
            log.warn("[milvus-kb] mirror remove {} failed: {}", docId, e.toString());
        }
    }

    private void deleteByDoc(String docId) {
        var del = client().delete(DeleteParam.newBuilder()
                .withCollectionName(collection)
                .withExpr("doc_id == \"" + escape(docId) + "\"").build());
        check(del, "deleteByDoc");
    }

    private void insertChunks(List<Chunk> chunkList, EmbeddingClient embedClient) {
        int n = chunkList.size();
        List<String> texts = chunkList.stream().map(Chunk::text).toList();

        // 向量化：只对 content，批量取回（用调用方指定的向量模型）
        List<float[]> vectors = new ArrayList<>(n);
        for (int i = 0; i < n; i += 16) {
            vectors.addAll(embedClient.embedBatch(
                    texts.subList(i, Math.min(i + 16, n))));
        }

        var docIdCol = new ArrayList<Object>(n);
        var titleCol = new ArrayList<Object>(n);
        var pageNoCol = new ArrayList<Object>(n);
        var contentCol = new ArrayList<Object>(n);
        var embeddingCol = new ArrayList<Object>(n);
        for (int i = 0; i < n; i++) {
            Chunk ch = chunkList.get(i);
            docIdCol.add(ch.docId());
            titleCol.add(clamp(ch.title(), 512));
            pageNoCol.add((long) (ch.pageNo() <= 0 ? 0 : ch.pageNo())); // Int64 字段 SDK 严格要求 Long，Integer 会拒绝
            contentCol.add(clamp(ch.text(), MAX_CONTENT_CHARS));
            embeddingCol.add(toFloats(vectors.get(i)));
        }

        for (int from = 0; from < n; from += 100) {
            int to = Math.min(from + 100, n);
            var r = client().insert(InsertParam.newBuilder()
                    .withCollectionName(collection)
                    .withFields(List.of(
                            new InsertParam.Field("doc_id", docIdCol.subList(from, to)),
                            new InsertParam.Field("title", titleCol.subList(from, to)),
                            new InsertParam.Field("page_no", pageNoCol.subList(from, to)),
                            new InsertParam.Field("content", contentCol.subList(from, to)),
                            new InsertParam.Field("embedding", embeddingCol.subList(from, to))))
                    .build());
            check(r, "insert");
        }
    }

    /** flush + 受控重试：最多 4 次、间隔 6s；全部失败仅告警（数据将由后台自动 flush 兜底）。 */
    private void flushWithRetry() {
        for (int i = 1; i <= 4; i++) {
            var r = client().flush(FlushParam.newBuilder()
                    .withCollectionNames(List.of(collection)).build());
            if (r.getStatus() == R.Status.Success.getCode()) {
                log.info("[milvus-kb] flush ok (第 {} 次)", i);
                return;
            }
            log.warn("[milvus-kb] flush 第 {} 次失败: {}", i, r.getMessage());
            try {
                Thread.sleep(6000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.warn("[milvus-kb] flush 多次失败，数据将由后台自动 flush 兜底");
    }

    /**
     * 向量检索：query 向量化后取 topK（COSINE 相似度，越大越相关）。
     *
     * @return 命中的分块（score 为 0~1 归一后的相似度），失败返回空列表
     */
    public List<VectorKbChunkStore.KbHit> search(String query, int topK, long budgetMs) {
        return search(query, topK, budgetMs, null);
    }

    /** 带向量模型的检索（embedding 为 null 用默认模型；README：查询向量须与入库向量同模型）。 */
    @Override
    public List<VectorKbChunkStore.KbHit> search(String query, int topK, long budgetMs, EmbeddingClient embed) {
        if (!available()) {
            return List.of();
        }
        ensureCollection();
        EmbeddingClient e = embed == null ? embedding : embed;
        List<Float> vec = toFloats(e.embedBatch(List.of(query)).get(0));
        var searchParam = SearchParam.newBuilder()
                .withCollectionName(collection)
                .withMetricType(MetricType.COSINE)
                .withConsistencyLevel(io.milvus.common.clientenum.ConsistencyLevelEnum.STRONG)
                .withOutFields(List.of("doc_id", "title", "page_no", "content"))
                .withVectors(List.of(vec))
                .withVectorFieldName("embedding")
                .withTopK(topK)
                .withParams("{\"ef\":64}")
                .build();
        var resp = client().search(searchParam);
        check(resp, "search");
        var wrapper = new io.milvus.response.SearchResultsWrapper(resp.getData().getResults());
        List<VectorKbChunkStore.KbHit> out = new ArrayList<>();
        for (var row : wrapper.getRowRecords()) {
            float cosine = row.get("distance") instanceof Number n ? n.floatValue() : 0f;
            out.add(new VectorKbChunkStore.KbHit(
                    String.valueOf(row.get("doc_id")),
                    row.get("title") == null ? "" : String.valueOf(row.get("title")),
                    row.get("content") == null ? "" : String.valueOf(row.get("content")),
                    row.get("page_no") instanceof Number pn ? pn.intValue() : null,
                    normalized(cosine)));
        }
        return out;
    }

    /** 集合内分块数量（运维/对账用）；失败返回 -1。 */
    @Override
    public long count() {
        try {
            var resp = client().query(QueryParam.newBuilder()
                    .withCollectionName(collection)
                    .withExpr("")
                    .withOutFields(List.of("count(*)"))
                    .build());
            var rows = new io.milvus.response.QueryResultsWrapper(resp.getData())
                    .getRowRecords();
            return rows.isEmpty() ? 0
                    : ((Number) rows.get(0).get("count(*)")).longValue();
        } catch (Exception e) {
            log.warn("[milvus-kb] count failed: {}", e.toString());
            return -1;
        }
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

    // ------------------------------------------------------------- utils

    /** COSINE 相似度(-1~1) → 0~1 归一，供统一阈值判定。 */
    private static float normalized(float cosine) {
        return Math.max(0f, Math.min(1f, (cosine + 1f) / 2f));
    }

    private static String clamp(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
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

    /** KB 分块命中：文档/标题/正文/页码 + 归一相似度。 */
    public record KbHit(String docId, String title, String content, Integer pageNo, float score) {
    }
}
