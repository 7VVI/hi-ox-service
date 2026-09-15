package com.hiox.storage.graph;

import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.Value;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.neo4j.driver.exceptions.SessionExpiredException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 知识图谱存储（Neo4j / Bolt）：文档抽取出的「实体 + 关系三元组」的图持久化与检索。
 *
 * <p>图模型（参考 WeKnora，收敛为库级命名空间）：
 * {@code (:Entity {libraryId, name, type, description, docIds[], chunks[]})-[:RELATES {type, description, docIds[], chunks[]}]->(:Entity)}。
 * 实体以 (libraryId, name) MERGE 去重，跨 chunk/文档累积出处；chunks 存 kb_chunk.chunk_id 字符串，
 * 供检索时回表取原文（失效 id 由 SQL 天然过滤）。</p>
 *
 * <p>可用性：懒连接 + 探活结果缓存（成功 30s / 失败 60s 内不重试）；
 * 不可用时写图抛 IllegalStateException（由抽取 Worker 计失败重试）、读图返回空（无崩溃原则）。</p>
 */
public final class Neo4jGraphStore {

    private static final Logger log = LoggerFactory.getLogger(Neo4jGraphStore.class);
    /** 实体/关系上累积的 chunk 出处上限（防长尾文档无限膨胀；超限保留最近出处）。 */
    private static final int MAX_CHUNK_REFS = 100;

    private final String uri;
    private final String username;
    private final String password;
    private volatile Driver driver;
    /** true=最近一次探活成功。探活结果短缓存，避免每条查询都打往返。 */
    private volatile boolean up;
    private final AtomicLong lastProbeAt = new AtomicLong(0);

    public Neo4jGraphStore(String uri, String username, String password) {
        this.uri = uri == null ? "" : uri.trim();
        this.username = username == null ? "" : username.trim();
        this.password = password == null ? "" : password;
    }

    /** uri 已配置才可用（配置开关与连接健康解耦）。 */
    public boolean configured() {
        return !uri.isBlank();
    }

    /** 配置 + 连接健康（探活缓存：成功 30s / 失败 60s）。 */
    public boolean available() {
        if (!configured()) {
            return false;
        }
        long now = System.currentTimeMillis();
        long last = lastProbeAt.get();
        if (up && now - last < 30_000L) {
            return true;
        }
        if (!up && now - last < 60_000L) {
            return false;
        }
        try {
            driver().verifyConnectivity();
            if (!up) {
                log.info("[neo4j] 图数据库连接就绪: {}", uri);
            }
            up = true;
        } catch (Exception e) {
            if (up) {
                log.warn("[neo4j] 图数据库不可达（图谱能力降级）: {}", e.toString());
            }
            up = false;
            closeDriver();
        }
        lastProbeAt.set(now);
        return up;
    }

    private synchronized Driver driver() {
        if (driver == null) {
            driver = GraphDatabase.driver(uri,
                    username.isBlank() ? AuthTokens.none() : AuthTokens.basic(username, password),
                    Config.builder().withConnectionTimeout(3, TimeUnit.SECONDS)
                            .withMaxConnectionPoolSize(10).build());
        }
        return driver;
    }

    private synchronized void closeDriver() {
        if (driver != null) {
            try {
                driver.close();
            } catch (Exception ignoreClose) {
                // 关闭失败无需处理（连接池随进程回收）
            }
            driver = null;
        }
    }

    /** 带一次瞬断重试的执行：ServiceUnavailable/SessionExpired 时重置连接再试一次。 */
    private <T> T execute(GraphOp<T> op) {
        if (!available()) {
            throw new IllegalStateException("neo4j 不可用（uri=" + (configured() ? uri : "未配置") + "）");
        }
        try {
            return run(op);
        } catch (ServiceUnavailableException | SessionExpiredException transientLost) {
            up = false;
            closeDriver();
            if (!available()) {
                throw new IllegalStateException("neo4j 连接丢失: " + transientLost.getMessage(), transientLost);
            }
            return run(op);
        }
    }

    private <T> T run(GraphOp<T> op) {
        try (Session session = driver().session()) {
            return op.run(session);
        }
    }

    @FunctionalInterface
    private interface GraphOp<T> {
        T run(Session session);
    }

    // ------------------------------------------------------------- 写入

    /**
     * 幂等合并一批三元组（单文档单次抽取的产物）。实体按 (libraryId, name) MERGE；
     * 同批次先按 name 去重，chunk 出处追加并截断到最近 {@value #MAX_CHUNK_REFS} 条。
     */
    public void mergeGraph(String libraryId, String docId, List<GraphTriple> triples) {
        if (triples == null || triples.isEmpty()) {
            return;
        }
        // 批内聚合：同一实体/关系的多个 chunk 出处合并为一个 rows（否则每实体只留首个出处）
        Map<String, NodeRow> nodes = new LinkedHashMap<>();
        Map<String, RelRow> rels = new LinkedHashMap<>();
        for (GraphTriple t : triples) {
            String s = nz(t.source());
            String tgt = nz(t.target());
            String chunkId = nz(t.chunkId());
            if (s.isEmpty() || tgt.isEmpty() || s.equals(tgt)) {
                continue;
            }
            nodes.computeIfAbsent(s + "\u0001" + nz(t.sourceType()),
                    k -> new NodeRow(s, nz(t.sourceType()), nz(t.sourceDesc()), new LinkedHashSet<>()))
                    .chunks().add(chunkId);
            nodes.computeIfAbsent(tgt + "\u0001" + nz(t.targetType()),
                    k -> new NodeRow(tgt, nz(t.targetType()), nz(t.targetDesc()), new LinkedHashSet<>()))
                    .chunks().add(chunkId);
            rels.computeIfAbsent(s + "\u0001" + tgt + "\u0001" + nz(t.relType()),
                    k -> new RelRow(s, tgt, nz(t.relType()), nz(t.relDesc()), new LinkedHashSet<>()))
                    .chunks().add(chunkId);
        }
        execute(session -> {
            session.executeWrite(tx -> {
                tx.run("""
                        UNWIND $rows AS r
                        MERGE (e:Entity {libraryId: $libraryId, name: r.name})
                        ON CREATE SET e.type = r.type, e.description = r.desc,
                                      e.docIds = [], e.chunks = []
                        SET e.type = coalesce(e.type, r.type),
                            e.description = CASE WHEN coalesce(e.description,'') = '' THEN r.desc
                                                 ELSE e.description END,
                            e.docIds = CASE WHEN $docId IN e.docIds THEN e.docIds
                                            ELSE coalesce(e.docIds,[]) + $docId END
                        FOREACH (c IN r.chunkIds |
                          SET e.chunks = CASE WHEN NOT c IN coalesce(e.chunks,[])
                                              THEN coalesce(e.chunks,[]) + c ELSE e.chunks END)
                        SET e.chunks = CASE WHEN size(e.chunks) > 100
                                            THEN e.chunks[(size(e.chunks) - 100)..] ELSE e.chunks END
                        """,
                        Map.of("rows", nodes.values().stream().map(n -> Map.of(
                                        "name", n.name(), "type", n.type(),
                                        "desc", n.desc(), "chunkIds", List.copyOf(n.chunks()))).toList(),
                                "libraryId", libraryId, "docId", docId));
                tx.run("""
                        UNWIND $rows AS r
                        MATCH (a:Entity {libraryId: $libraryId, name: r.source})
                        MATCH (b:Entity {libraryId: $libraryId, name: r.target})
                        MERGE (a)-[rel:RELATES {type: r.type}]->(b)
                        ON CREATE SET rel.docIds = [], rel.chunks = [], rel.description = r.desc
                        SET rel.description = CASE WHEN coalesce(rel.description,'') = '' THEN r.desc
                                                   ELSE rel.description END,
                            rel.docIds = CASE WHEN $docId IN rel.docIds THEN rel.docIds
                                              ELSE rel.docIds + $docId END
                        FOREACH (c IN r.chunkIds |
                          SET rel.chunks = CASE WHEN NOT c IN coalesce(rel.chunks,[])
                                                THEN coalesce(rel.chunks,[]) + c ELSE rel.chunks END)
                        SET rel.chunks = CASE WHEN size(rel.chunks) > 100
                                              THEN rel.chunks[(size(rel.chunks) - 100)..] ELSE rel.chunks END
                        """,
                        Map.of("rows", rels.values().stream().map(r -> Map.of(
                                        "source", r.source(), "target", r.target(),
                                        "type", r.type(), "desc", r.desc(),
                                        "chunkIds", List.copyOf(r.chunks()))).toList(),
                                "libraryId", libraryId, "docId", docId));
                return null;
            });
            return null;
        });
    }

    /** 批内聚合行（节点/关系各自携带出处 chunk 集合）。 */
    private record NodeRow(String name, String type, String desc, java.util.LinkedHashSet<String> chunks) {
    }

    private record RelRow(String source, String target, String type, String desc,
                          java.util.LinkedHashSet<String> chunks) {
    }

    /** 摘除一个文档对图谱的贡献：docIds/chunks 引用清空后，无归属的节点连边删除。 */
    public void purgeDoc(String libraryId, String docId, List<String> chunkIds) {
        List<String> chunks = chunkIds == null ? List.of() : chunkIds;
        execute(session -> {
            session.executeWrite(tx -> {
                tx.run("""
                        MATCH (a:Entity {libraryId: $libraryId})-[r:RELATES]->(b:Entity {libraryId: $libraryId})
                        WHERE $docId IN r.docIds
                        SET r.docIds = [d IN r.docIds WHERE d <> $docId],
                            r.chunks = [c IN r.chunks WHERE NOT c IN $chunkIds]
                        WITH r WHERE size(r.docIds) = 0 DELETE r
                        """, Map.of("libraryId", libraryId, "docId", docId, "chunkIds", chunks));
                tx.run("""
                        MATCH (e:Entity {libraryId: $libraryId})
                        WHERE $docId IN e.docIds
                        SET e.docIds = [d IN e.docIds WHERE d <> $docId],
                            e.chunks = [c IN e.chunks WHERE NOT c IN $chunkIds]
                        WITH e WHERE size(e.docIds) = 0 DETACH DELETE e
                        """, Map.of("libraryId", libraryId, "docId", docId, "chunkIds", chunks));
                return null;
            });
            return null;
        });
    }

    /** 清空整个库的子图（库删除时调用）。 */
    public void purgeLibrary(String libraryId) {
        execute(session -> {
            session.executeWrite(tx -> {
                tx.run("MATCH (e:Entity {libraryId: $libraryId}) DETACH DELETE e",
                        Map.of("libraryId", libraryId));
                return null;
            });
            return null;
        });
    }

    // ------------------------------------------------------------- 检索

    /** 关键词命中实体并取一跳邻居：图谱检索路的核心查询。
     *  按实体出处 chunk 数排序取前 nodeLimit 个，再展开无向一跳关系。 */
    public List<EntityHit> searchByKeywords(List<String> libraryIds, List<String> keywords, int nodeLimit) {
        if (libraryIds.isEmpty() || keywords.isEmpty()) {
            return List.of();
        }
        return execute(session -> {
            List<EntityHit> hits = new ArrayList<>();
            session.executeRead(tx -> {
                var result = tx.run("""
                        MATCH (e:Entity) WHERE e.libraryId IN $libs
                          AND ANY(k IN $keys WHERE e.name CONTAINS k)
                        WITH e ORDER BY size(coalesce(e.chunks,[])) DESC LIMIT $limit
                        MATCH (e)-[r:RELATES]-(m:Entity)
                        RETURN e, r, m, e.chunks AS chunks ORDER BY e.name
                        """, Map.of("libs", libraryIds, "keys", keywords, "limit", nodeLimit));
                Map<String, EntityHit> byId = new LinkedHashMap<>();
                for (Record rec : result.list()) {
                    org.neo4j.driver.types.Node node = rec.get("e").asNode();
                    String id = node.elementId();
                    String name = node.get("name").asString("");
                    EntityHit hit = byId.computeIfAbsent(id,
                            k -> new EntityHit(id, name, node.get("type").asString(""),
                                    node.get("description").asString(""), strList(rec.get("chunks")),
                                    new ArrayList<>()));
                    Value r = rec.get("r");
                    if (!r.isNull()) {
                        org.neo4j.driver.types.Relationship rel = r.asRelationship();
                        Value m = rec.get("m");
                        String other = m.asNode().get("name").asString("");
                        boolean forward = rel.startNodeId() == node.id();
                        hit.relations().add(new RelationView(
                                rel.get("type").asString(""),
                                rel.get("description").asString(""),
                                forward ? name : other,
                                forward ? other : name));
                    }
                }
                hits.addAll(byId.values());
                return null;
            });
            return hits;
        });
    }

    /** 库级全图（可视化用）：按度数取前 nodeLimit 个节点与其间的边。 */
    public GraphFull fullGraph(String libraryId, int nodeLimit) {
        return execute(session -> {
            GraphFull full = session.executeRead(tx -> {
                var nodesRes = tx.run("""
                        MATCH (e:Entity {libraryId: $libraryId})
                        WITH e, count { (e)--() } AS degree
                        ORDER BY degree DESC LIMIT $limit
                        RETURN e, degree ORDER BY degree DESC
                        """, Map.of("libraryId", libraryId, "limit", nodeLimit));
                List<GraphNode> nodes = new ArrayList<>();
                Set<String> names = new HashSet<>();
                for (Record rec : nodesRes.list()) {
                    org.neo4j.driver.types.Node node = rec.get("e").asNode();
                    String name = node.get("name").asString("");
                    names.add(name);
                    nodes.add(new GraphNode(node.elementId(), name, node.get("type").asString(""),
                            rec.get("degree").asInt()));
                }
                List<GraphEdge> edges = new ArrayList<>();
                if (!names.isEmpty()) {
                    var edgesRes = tx.run("""
                            MATCH (a:Entity {libraryId: $libraryId})-[r:RELATES]->(b:Entity {libraryId: $libraryId})
                            WHERE a.name IN $names AND b.name IN $names
                            RETURN a.name AS source, b.name AS target,
                                   r.type AS type, r.description AS description
                            """, Map.of("libraryId", libraryId, "names", names));
                    for (Record rec : edgesRes.list()) {
                        edges.add(new GraphEdge(rec.get("source").asString(""),
                                rec.get("target").asString(""), rec.get("type").asString(""),
                                rec.get("description").asString("")));
                    }
                }
                return new GraphFull(nodes, edges);
            });
            return full;
        });
    }

    /** 实体详情：属性 + 全部一跳关系（实体点击下钻用）。 */
    public EntityDetail entityDetail(String elementId) {
        return execute(session -> session.executeRead(tx -> {
            var result = tx.run("""
                    MATCH (e) WHERE elementId(e) = $id
                    OPTIONAL MATCH (e)-[r:RELATES]-(m:Entity)
                    RETURN e, r, m
                    """, Map.of("id", elementId));
            List<EntityHit> hits = collectEntityHits(result.list());
            if (hits.isEmpty()) {
                return null;
            }
            EntityHit hit = hits.get(0);
            var extra = tx.run("""
                    MATCH (e) WHERE elementId(e) = $id
                    RETURN e.docIds AS docIds, e.chunks AS chunks
                    """, Map.of("id", elementId)).single();
            return new EntityDetail(hit.elementId(), hit.name(), hit.type(), hit.description(),
                    strList(extra.get("docIds")), strList(extra.get("chunks")), hit.relations());
        }));
    }

    /** 文档贡献的 top 实体（按度数；Wiki 词条页生成的输入）。 */
    public List<DocEntityRef> docEntities(String libraryId, String docId, int topN) {
        return execute(session -> session.executeRead(tx -> {
            var result = tx.run("""
                    MATCH (e:Entity {libraryId: $libraryId}) WHERE $docId IN e.docIds
                    WITH e, count { (e)--() } AS degree
                    ORDER BY degree DESC LIMIT $n
                    RETURN e, degree
                    """, Map.of("libraryId", libraryId, "docId", docId, "n", topN));
            List<DocEntityRef> out = new ArrayList<>();
            for (Record rec : result.list()) {
                org.neo4j.driver.types.Node node = rec.get("e").asNode();
                out.add(new DocEntityRef(node.elementId(), node.get("name").asString(""),
                        node.get("type").asString(""), node.get("description").asString(""),
                        rec.get("degree").asInt(), strList(node.get("chunks"))));
            }
            return out;
        }));
    }

    /** 库级图谱统计（节点/关系总数 + 实体类型分布）。 */
    public GraphStats stats(String libraryId) {
        return execute(session -> session.executeRead(tx -> {
            long nodes = tx.run("MATCH (e:Entity {libraryId: $l}) RETURN count(e) AS c",
                    Map.of("l", libraryId)).single().get("c").asLong();
            long rels = tx.run("""
                    MATCH (:Entity {libraryId: $l})-[r:RELATES]->(:Entity {libraryId: $l})
                    RETURN count(r) AS c
                    """, Map.of("l", libraryId)).single().get("c").asLong();
            List<GraphStats.TypeCount> byType = new ArrayList<>();
            tx.run("""
                    MATCH (e:Entity {libraryId: $l}) RETURN e.type AS type, count(*) AS c
                    ORDER BY c DESC LIMIT 20
                    """, Map.of("l", libraryId))
                    .forEachRemaining(rec -> byType.add(new GraphStats.TypeCount(
                            rec.get("type").asString(""), rec.get("c").asLong())));
            return new GraphStats(nodes, rels, byType);
        }));
    }

    // ------------------------------------------------------------- utils

    private static List<EntityHit> collectEntityHits(List<Record> records) {
        Map<String, EntityHit> byId = new LinkedHashMap<>();
        for (Record rec : records) {
            Value e = rec.get("e");
            if (e.isNull()) {
                continue;
            }
            org.neo4j.driver.types.Node node = e.asNode();
            String id = node.elementId();
            String name = node.get("name").asString("");
            EntityHit hit = byId.computeIfAbsent(id, k -> new EntityHit(id,
                    name, node.get("type").asString(""),
                    node.get("description").asString(""), List.of(), new ArrayList<>()));
            Value r = rec.get("r");
            Value m = rec.get("m");
            if (!r.isNull() && !m.isNull()) {
                org.neo4j.driver.types.Relationship rel = r.asRelationship();
                String other = m.asNode().get("name").asString("");
                boolean forward = rel.startNodeId() == node.id();
                hit.relations().add(new RelationView(rel.get("type").asString(""),
                        rel.get("description").asString(""),
                        forward ? name : other,
                        forward ? other : name));
            }
        }
        return new ArrayList<>(byId.values());
    }

    private static List<String> strList(Value v) {
        if (v == null || v.isNull()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        v.values().forEach(x -> out.add(x.asString("")));
        return out;
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }

    /** elementId → Neo4j Browser / 可视化跳转 URL（调试用）。 */
    @SuppressWarnings("unused")
    private static String browserUrl(String encoded) {
        return URLEncoder.encode(encoded, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------- 数据结构

    /** 一条抽取产物：source —[relType]→ target（含双端类型/描述与出处 chunk）。 */
    public record GraphTriple(String source, String sourceType, String sourceDesc,
                              String target, String targetType, String targetDesc,
                              String relType, String relDesc, String chunkId) {
    }

    /** 关键词检索命中：实体 + 出处 chunk + 一跳关系（有向视图已还原为 source→target）。 */
    public record EntityHit(String elementId, String name, String type, String description,
                            List<String> chunks, List<RelationView> relations) {
    }

    public record RelationView(String type, String description, String sourceName, String targetName) {
    }

    public record GraphNode(String elementId, String name, String type, int degree) {
    }

    public record GraphEdge(String sourceName, String targetName, String type, String description) {
    }

    public record GraphFull(List<GraphNode> nodes, List<GraphEdge> edges) {
    }

    public record EntityDetail(String elementId, String name, String type, String description,
                               List<String> docIds, List<String> chunks, List<RelationView> relations) {
    }

    public record DocEntityRef(String elementId, String name, String type, String description,
                               int degree, List<String> chunks) {
    }

    public record GraphStats(long nodes, long relations, List<TypeCount> byType) {
        public record TypeCount(String type, long count) {
        }
    }
}
