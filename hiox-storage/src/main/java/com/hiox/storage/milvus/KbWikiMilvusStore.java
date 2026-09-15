package com.hiox.storage.milvus;

import com.hiox.model.embed.EmbeddingClient;
import io.milvus.param.R;
import io.milvus.param.collection.FieldType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Milvus Wiki 百科向量镜像（kb_wiki 集合）：wiki 页正文向量化，提供百科语义检索路。
 * MySQL kb_wiki_page 是文本事实源，本集合是可随时重建的镜像；
 * 字段比 kb_knowledge 多 library_id（检索按启用库过滤）与 page_id（按页删旧插新）。
 */
public final class KbWikiMilvusStore {

    private static final Logger log = LoggerFactory.getLogger(KbWikiMilvusStore.class);

    public static final String COLLECTION = "kb_wiki";
    private static final int MAX_CONTENT_CHARS = 8000;

    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int dim;
    private final EmbeddingClient embedding;
    private final String collection;
    private volatile io.milvus.client.MilvusServiceClient client;
    private volatile boolean ready;

    public KbWikiMilvusStore(String host, int port, String username, String password,
                             int dim, EmbeddingClient embedding) {
        this(host, port, username, password, dim, embedding, COLLECTION);
    }

    /** collection 可覆盖（冒烟/隔离测试用独立集合）。 */
    public KbWikiMilvusStore(String host, int port, String username, String password,
                             int dim, EmbeddingClient embedding, String collection) {
        this.host = host;
        this.port = port;
        this.username = username;
        this.password = password;
        this.dim = dim;
        this.embedding = embedding;
        this.collection = collection;
    }

    public boolean available() {
        return host != null && !host.isBlank() && embedding != null;
    }

    private synchronized io.milvus.client.MilvusServiceClient client() {
        if (client == null) {
            var builder = io.milvus.param.ConnectParam.newBuilder()
                    .withHost(host).withPort(port);
            if (username != null && !username.isBlank()) {
                builder.withAuthorization(username, password == null ? "" : password);
            }
            client = new io.milvus.client.MilvusServiceClient(builder.build());
            log.info("[milvus-wiki] connected {}:{}", host, port);
        }
        return client;
    }

    /** 幂等初始化：建集合 → page_id/library_id 倒排 + HNSW 向量索引 → 加载。 */
    public synchronized void ensureCollection() {
        if (ready) {
            return;
        }
        Boolean exists = client().hasCollection(
                io.milvus.param.collection.HasCollectionParam.newBuilder()
                        .withCollectionName(collection).build()).getData();
        if (!exists) {
            FieldType id = FieldType.newBuilder().withName("id")
                    .withDataType(io.milvus.grpc.DataType.Int64)
                    .withPrimaryKey(true).withAutoID(true).build();
            FieldType pageId = FieldType.newBuilder().withName("page_id")
                    .withDataType(io.milvus.grpc.DataType.Int64).build();
            FieldType libraryId = FieldType.newBuilder().withName("library_id")
                    .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(64).build();
            FieldType docId = FieldType.newBuilder().withName("doc_id")
                    .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(64).build();
            FieldType title = FieldType.newBuilder().withName("title")
                    .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(512).build();
            FieldType pageType = FieldType.newBuilder().withName("page_type")
                    .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(16).build();
            FieldType content = FieldType.newBuilder().withName("content")
                    .withDataType(io.milvus.grpc.DataType.VarChar).withMaxLength(8192).build();
            FieldType vec = FieldType.newBuilder().withName("embedding")
                    .withDataType(io.milvus.grpc.DataType.FloatVector).withDimension(dim).build();

            var r = client().createCollection(io.milvus.param.collection.CreateCollectionParam.newBuilder()
                    .withCollectionName(collection)
                    .withFieldTypes(List.of(id, pageId, libraryId, docId, title, pageType, content, vec))
                    .build());
            check(r, "createCollection");
            log.info("[milvus-wiki] collection {} created (dim={})", collection, dim);
        }
        createIndexIfMissing(collection, "embedding",
                io.milvus.param.IndexType.HNSW, io.milvus.param.MetricType.COSINE,
                "{\"M\":16,\"efConstruction\":200}");
        createIndexIfMissing(collection, "page_id", io.milvus.param.IndexType.INVERTED, null, "");
        createIndexIfMissing(collection, "library_id", io.milvus.param.IndexType.INVERTED, null, "");
        var load = client().loadCollection(io.milvus.param.collection.LoadCollectionParam.newBuilder()
                .withCollectionName(collection).build());
        check(load, "loadCollection");
        ready = true;
    }

    private void createIndexIfMissing(String collection, String field,
                                      io.milvus.param.IndexType type,
                                      io.milvus.param.MetricType metric, String extra) {
        var desc = client().describeIndex(io.milvus.param.index.DescribeIndexParam.newBuilder()
                .withCollectionName(collection).build());
        boolean exists = desc.getStatus() == R.Status.Success.getCode()
                && desc.getData().getIndexDescriptionsList().stream()
                        .anyMatch(d -> field.equals(d.getFieldName()));
        if (exists) {
            return;
        }
        var b = io.milvus.param.index.CreateIndexParam.newBuilder()
                .withCollectionName(collection).withFieldName(field).withIndexType(type);
        if (metric != null) {
            b.withMetricType(metric);
        }
        if (extra != null && !extra.isBlank()) {
            b.withExtraParam(extra);
        }
        var r = client().createIndex(b.build());
        check(r, "createIndex " + field);
    }

    /** 单页镜像：按 page_id 删旧 → 向量化插入 → flush（best-effort，失败仅告警）。 */
    public void replacePage(long pageId, String libraryId, String docId, String title,
                            String pageType, String content) {
        if (!available()) {
            return;
        }
        try {
            ensureCollection();
            deleteByExpr("page_id == " + pageId);
            insertPages(List.of(new WikiRow(pageId, libraryId, docId, title, pageType, content)), embedding);
            client().flush(io.milvus.param.collection.FlushParam.newBuilder()
                    .withCollectionNames(List.of(collection)).build());
        } catch (Exception e) {
            log.warn("[milvus-wiki] replacePage {} failed (向量镜像暂时落后): {}", pageId, e.toString());
        }
    }

    /** 整库重嵌（重建/批量生成后调用）。 */
    public void replaceLibrary(String libraryId, List<WikiRow> pages) {
        if (!available() || pages == null || pages.isEmpty()) {
            return;
        }
        try {
            ensureCollection();
            deleteByExpr("library_id == \"" + escape(libraryId) + "\"");
            insertPages(pages, embedding);
            client().flush(io.milvus.param.collection.FlushParam.newBuilder()
                    .withCollectionNames(List.of(collection)).build());
        } catch (Exception e) {
            log.warn("[milvus-wiki] replaceLibrary {} failed: {}", libraryId, e.toString());
        }
    }

    public void removeByPage(long pageId) {
        if (!available()) {
            return;
        }
        try {
            ensureCollection();
            deleteByExpr("page_id == " + pageId);
        } catch (Exception e) {
            log.warn("[milvus-wiki] removeByPage {} failed: {}", pageId, e.toString());
        }
    }

    public void removeByLibrary(String libraryId) {
        if (!available()) {
            return;
        }
        try {
            ensureCollection();
            deleteByExpr("library_id == \"" + escape(libraryId) + "\"");
        } catch (Exception e) {
            log.warn("[milvus-wiki] removeByLibrary {} failed: {}", libraryId, e.toString());
        }
    }

    /** 库范围语义检索（score 为 0~1 归一 COSINE）；失败返回空列表。 */
    public List<WikiHit> search(String query, List<String> libraryIds, int topK, long budgetMs) {
        if (!available() || libraryIds.isEmpty()) {
            return List.of();
        }
        try {
            ensureCollection();
            String expr = "library_id in [" + libraryIds.stream()
                    .map(l -> "\"" + escape(l) + "\"").reduce((a, b) -> a + "," + b).orElse("") + "]";
            List<Float> vec = toFloats(embedding.embedBatch(List.of(query)).get(0));
            var resp = client().search(io.milvus.param.dml.SearchParam.newBuilder()
                    .withCollectionName(collection)
                    .withMetricType(io.milvus.param.MetricType.COSINE)
                    .withConsistencyLevel(io.milvus.common.clientenum.ConsistencyLevelEnum.STRONG)
                    .withOutFields(List.of("page_id", "library_id", "doc_id", "title", "page_type", "content"))
                    .withVectors(List.of(vec))
                    .withVectorFieldName("embedding")
                    .withExpr(expr)
                    .withTopK(topK)
                    .withParams("{\"ef\":64}")
                    .build());
            check(resp, "search");
            var wrapper = new io.milvus.response.SearchResultsWrapper(resp.getData().getResults());
            List<WikiHit> out = new ArrayList<>();
            for (var row : wrapper.getRowRecords()) {
                float cosine = row.get("distance") instanceof Number n ? n.floatValue() : 0f;
                out.add(new WikiHit(
                        row.get("page_id") instanceof Number pn ? pn.longValue() : -1L,
                        String.valueOf(row.get("library_id")),
                        String.valueOf(row.get("doc_id")),
                        row.get("title") == null ? "" : String.valueOf(row.get("title")),
                        row.get("page_type") == null ? "" : String.valueOf(row.get("page_type")),
                        row.get("content") == null ? "" : String.valueOf(row.get("content")),
                        normalized(cosine)));
            }
            return out;
        } catch (Exception e) {
            log.warn("[milvus-wiki] search failed: {}", e.toString());
            return List.of();
        }
    }

    /** 向量镜像行（服务层组装后写入）。 */
    public record WikiRow(long pageId, String libraryId, String docId, String title,
                          String pageType, String content) {
    }

    public record WikiHit(long pageId, String libraryId, String docId, String title,
                          String pageType, String content, float score) {
    }

    // ------------------------------------------------------------- internals

    private void insertPages(List<WikiRow> rows, EmbeddingClient embedClient) {
        int n = rows.size();
        List<String> texts = rows.stream().map(r -> r.title() + "\n" + r.content()).toList();
        List<float[]> vectors = new ArrayList<>(n);
        for (int i = 0; i < n; i += 16) {
            vectors.addAll(embedClient.embedBatch(texts.subList(i, Math.min(i + 16, n))));
        }
        var pageIdCol = new ArrayList<Object>(n);
        var libraryCol = new ArrayList<Object>(n);
        var docCol = new ArrayList<Object>(n);
        var titleCol = new ArrayList<Object>(n);
        var typeCol = new ArrayList<Object>(n);
        var contentCol = new ArrayList<Object>(n);
        var embeddingCol = new ArrayList<Object>(n);
        for (int i = 0; i < n; i++) {
            WikiRow r = rows.get(i);
            pageIdCol.add(r.pageId());
            libraryCol.add(r.libraryId());
            docCol.add(r.docId() == null ? "" : r.docId());
            titleCol.add(clamp(r.title(), 512));
            typeCol.add(clamp(r.pageType(), 16));
            contentCol.add(clamp(r.content(), MAX_CONTENT_CHARS));
            embeddingCol.add(toFloats(vectors.get(i)));
        }
        for (int from = 0; from < n; from += 100) {
            int to = Math.min(from + 100, n);
            var r = client().insert(io.milvus.param.dml.InsertParam.newBuilder()
                    .withCollectionName(collection)
                    .withFields(List.of(
                            new io.milvus.param.dml.InsertParam.Field("page_id", pageIdCol.subList(from, to)),
                            new io.milvus.param.dml.InsertParam.Field("library_id", libraryCol.subList(from, to)),
                            new io.milvus.param.dml.InsertParam.Field("doc_id", docCol.subList(from, to)),
                            new io.milvus.param.dml.InsertParam.Field("title", titleCol.subList(from, to)),
                            new io.milvus.param.dml.InsertParam.Field("page_type", typeCol.subList(from, to)),
                            new io.milvus.param.dml.InsertParam.Field("content", contentCol.subList(from, to)),
                            new io.milvus.param.dml.InsertParam.Field("embedding", embeddingCol.subList(from, to))))
                    .build());
            check(r, "insert");
        }
    }

    private void deleteByExpr(String expr) {
        var del = client().delete(io.milvus.param.dml.DeleteParam.newBuilder()
                .withCollectionName(collection).withExpr(expr).build());
        check(del, "delete " + expr);
    }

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
}
