package com.hiox.server.service.wiki.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.common.Json;
import com.hiox.common.util.Digests;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.server.service.support.LlmOnce;
import com.hiox.server.service.wiki.WikiGenerateService;
import com.hiox.server.service.wiki.WikiLinkify;
import com.hiox.storage.graph.Neo4jGraphStore;
import com.hiox.storage.milvus.KbWikiMilvusStore;
import com.hiox.storage.mysql.entity.KbChunkEntity;
import com.hiox.storage.mysql.entity.KbWikiPageEntity;
import com.hiox.storage.mysql.leaf.LeafIdGenerator;
import com.hiox.storage.mysql.mapper.KbChunkMapper;
import com.hiox.storage.mysql.mapper.KbWikiPageMapper;
import com.hiox.storage.mysql.vo.KbChunkItemVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wiki 百科生成服务实现：文档摄取后 LLM 自动生成互链百科页。
 *
 * <p>页面构成：每文档摘要页 + 实体词条页（生成前先做一次概念聚类 LLM 调用，
 * 词条记录 category 供树视图按「文档 → 概念分类 → 词条」分层）+ 库级索引页。
 * 生成后全库 linkify 并重算出链；正文向量镜像到 Milvus kb_wiki。</p>
 */
@Service
public class WikiGenerateServiceImpl implements WikiGenerateService {

    private static final Logger log = LoggerFactory.getLogger(WikiGenerateServiceImpl.class);

    private static final String SUMMARY_SYSTEM = """
            你是百科编辑。基于给定材料为文档撰写一篇结构完整的 Markdown 百科摘要页，结构如下：
            ## 概述（2~3 句话概括文档核心内容）
            ## 核心内容（按材料主题分 2~4 个 #### 小节：分点列出参数、步骤、注意事项等事实；\
            多项同类参数优先用 Markdown 表格呈现）
            ## 关键实体（列出材料中最核心的实体/概念名称，每行一个，供系统生成互链）
            要求：只使用材料中的事实，数字与术语必须与原文一致；直接输出 Markdown。""";

    private static final String ENTITY_SYSTEM = """
            你是百科编辑。基于给定材料为实体撰写一篇 Markdown 百科词条，结构如下：
            ## 概述（1~2 句定义式开头：说明它是什么、属于什么/用于什么）
            ## 核心信息（分点列出材料中与该实体相关的事实：参数用「名称：值」形式、\
            相关操作与注意事项；多项同类参数优先用 Markdown 表格呈现）
            ## 关联（材料中与该实体相关的其他实体名称，每行一个，名称保持原文写法）
            ## 常见问题（可选：材料支持的与该实体相关的典型问题及简答；无则省略本节）
            要求：只使用材料中的事实，不编造；术语和名称与原文保持一致；直接输出 Markdown。""";

    private static final String CLUSTER_SYSTEM = """
            你是知识架构师。给定一组从文档中抽取的实体（名称+类型+描述），完成两项任务：
            一、概念分类：设计 3~8 个分类（分类名 2~6 个字），每个实体归入恰好一个分类，\
            不要造出只含一个冷门实体的碎片分类；
            二、别名归并：把指向同一事物的不同叫法合并为一组，给出最规范完整的名称作为 canonical，\
            其余作为 same（例如「BT-52 锂电池」「电池 BT-52」「BT-52 电池」是同一事物）。
            严格只输出 JSON：
            {"categories":[{"name":"分类名","entities":["实体名","实体名"]}],
             "aliases":[{"canonical":"规范名","same":["别名1","别名2"]}]}
            无法归类的实体不要出现在 aliases 里。""";

    private static final int SUMMARY_CHUNKS = 30;
    private static final int MATERIAL_CHARS = 12000;
    /** 实体词条材料：挂载切片取前 6 片、每片 1200 字、总材闭上限 8000 字（信息量对齐 WeKnora） */
    private static final int ENTITY_CHUNKS = 6;
    private static final int ENTITY_CHUNK_CHARS = 1200;
    private static final int ENTITY_MATERIAL_TOTAL = 8000;

    private final ChatModelClient chat;
    private final KbWikiPageMapper wikiPages;
    private final KbChunkMapper kbChunks;
    private final Neo4jGraphStore graphStore;
    private final KbWikiMilvusStore wikiVectors;
    private final LeafIdGenerator leaf;
    private final int maxEntityPages;
    private final Duration llmTimeout;

    public WikiGenerateServiceImpl(ChatModelClient chat,
                                   KbWikiPageMapper wikiPages,
                                   KbChunkMapper kbChunks,
                                   Neo4jGraphStore graphStore,
                                   KbWikiMilvusStore wikiVectors,
                                   LeafIdGenerator leaf,
                                   @Value("${hiox.graph.wiki.max-entity-pages-per-doc:10}") int maxEntityPages,
                                   @Value("${hiox.graph.wiki.llm-timeout-seconds:90}") long llmTimeoutSeconds) {
        this.chat = chat;
        this.wikiPages = wikiPages;
        this.kbChunks = kbChunks;
        this.graphStore = graphStore;
        this.wikiVectors = wikiVectors;
        this.leaf = leaf;
        this.maxEntityPages = Math.max(0, maxEntityPages);
        this.llmTimeout = Duration.ofSeconds(llmTimeoutSeconds);
    }

    @Override
    public int generateForDoc(com.hiox.storage.mysql.entity.KbDocumentEntity doc,
                              boolean includeEntityPages) throws Exception {
        String libraryId = doc.getLibraryId();
        String docId = doc.getDocId();
        // 重建语义：先清该文档旧页的向量镜像（重建会生成新 pageId，不清理则 Milvus 残留累积），再删旧页
        try {
            for (KbWikiPageEntity old : wikiPages.selectByLibrary(libraryId)) {
                if (docId.equals(old.getDocId())) {
                    wikiVectors.removeByPage(old.getPageId());
                }
            }
        } catch (Exception ignoreCleanup) {
            // 旧镜像清理失败不阻塞重建（全库重建另有按库清理兜底）
        }
        wikiPages.deleteByDoc(libraryId, docId);

        List<KbChunkItemVO> chunkList = kbChunks.selectByDocument(docId, "", SUMMARY_CHUNKS, 0);
        if (chunkList.isEmpty()) {
            log.info("[wiki] {} 无切片，跳过生成", docId);
            return 0;
        }
        String material = joinChunks(chunkList, MATERIAL_CHARS);
        int generated = 0;

        // ① 摘要页
        String title = doc.getTitle() == null || doc.getTitle().isBlank() ? docId : doc.getTitle();
        String summary = LlmOnce.complete(chat, SUMMARY_SYSTEM,
                "## 文档标题\n" + title + "\n\n## 材料\n" + material, 2000, 0.3d,
                llmTimeout, llmTimeout);
        upsertPage(libraryId, docId, docId, title, "SUMMARY", summary, "",
                List.of(), sourceRefs(docId, chunkList.subList(0, Math.min(3, chunkList.size()))));
        generated++;

        // ② 实体词条页（复用图谱实体；单实体失败跳过不放弃整文档）
        if (includeEntityPages && maxEntityPages > 0 && graphStore.available()) {
            try {
                List<Neo4jGraphStore.DocEntityRef> refs = graphStore.docEntities(libraryId, docId, maxEntityPages);
                // 概念聚类 + 别名归并（各 1 次 LLM 调用的一部分）：同名异写的实体（如「BT-52 锂电池」与
                // 「电池 BT-52」）合并为一个词条并写入别名，供互链匹配；聚类/归并失败仅退化为不分组不去重
                ClusterResult cluster = clusterEntities(refs);
                Map<String, MergedEntity> merged = new LinkedHashMap<>();
                for (Neo4jGraphStore.DocEntityRef ref : refs) {
                    merged.computeIfAbsent(cluster.canonicalOf(ref.name()),
                            k -> new MergedEntity(k)).absorb(ref);
                }
                for (MergedEntity m : merged.values()) {
                    try {
                        generateEntityPage(libraryId, docId, m, cluster);
                        generated++;
                    } catch (Exception perEntity) {
                        log.warn("[wiki] {} 实体词条 {} 生成失败（跳过）: {}",
                                docId, m.displayName(), perEntity.toString());
                    }
                }
            } catch (Exception graphLookup) {
                log.warn("[wiki] {} 图谱实体读取失败（仅生成摘要页）: {}", docId, graphLookup.toString());
            }
        }

        // ③ 库级索引 + 全库互链 + 向量镜像
        refreshIndexAndLinks(libraryId);
        log.info("[wiki] {} 生成完成（{} 页）", docId, generated);
        return generated;
    }

    /**
     * 别名归并后的规范实体：组内成员共享一个词条页（页面名取信息量最大的名称，其余进别名），
     * 出处 chunk 按序合并（图谱实体的 chunks 本就跨文档累积，因此共享实体的材料天然覆盖全库）。
     */
    private static final class MergedEntity {
        private final String canonical;
        private final List<Neo4jGraphStore.DocEntityRef> members = new ArrayList<>();

        MergedEntity(String canonical) {
            this.canonical = canonical;
        }

        void absorb(Neo4jGraphStore.DocEntityRef ref) {
            members.add(ref);
        }

        List<Neo4jGraphStore.DocEntityRef> members() {
            return members;
        }

        /** 页面展示名：组内最长的名称（信息量最大；如「BT-52 锂电池」优于「BT-52」）。 */
        String displayName() {
            return members.stream().map(Neo4jGraphStore.DocEntityRef::name)
                    .max(java.util.Comparator.comparingInt(String::length)).orElse(canonical);
        }

        String type() {
            return members.stream().map(Neo4jGraphStore.DocEntityRef::type)
                    .filter(t -> !t.isBlank()).findFirst().orElse("");
        }

        String description() {
            return members.stream().map(Neo4jGraphStore.DocEntityRef::description)
                    .filter(d -> !d.isBlank())
                    .max(java.util.Comparator.comparingInt(String::length)).orElse("");
        }

        /** 别名：组内除展示名外的全部叫法（含 LLM 给出的规范名若与之不同）。 */
        List<String> aliases(String displayName) {
            java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
            if (!canonical.equals(displayName) && !canonical.isBlank()) {
                out.add(canonical);
            }
            for (Neo4jGraphStore.DocEntityRef m : members) {
                if (!m.name().equals(displayName) && !m.name().isBlank()) {
                    out.add(m.name());
                }
            }
            return new ArrayList<>(out);
        }

        /** 出处 chunk：组内成员的挂载切片按序合并去重。 */
        List<String> chunkIds() {
            java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
            for (Neo4jGraphStore.DocEntityRef m : members) {
                out.addAll(m.chunks());
            }
            return new ArrayList<>(out);
        }
    }

    /** 单个规范实体的词条页：合并材料 → LLM 词条 → 带别名与 chunk 级溯源落库。 */
    private void generateEntityPage(String libraryId, String docId, MergedEntity m,
                                    ClusterResult cluster) throws Exception {
        List<KbChunkEntity> rows = materialChunks(m.chunkIds(), ENTITY_CHUNKS);
        String material = joinChunkRows(rows, ENTITY_CHUNK_CHARS, ENTITY_MATERIAL_TOTAL);
        if (material.isBlank()) {
            material = "（无直接材料，仅按实体描述撰写概述）";
        }
        String displayName = m.displayName();
        String user = "## 实体\n名称：" + displayName + "\n类型：" + m.type()
                + (m.description().isBlank() ? "" : "\n描述：" + m.description())
                + (m.aliases(displayName).isEmpty() ? "" :
                   "\n别名（同一事物的其他叫法，正文中应使用原文名称）：" + String.join("、", m.aliases(displayName)))
                + "\n\n## 材料\n" + material;
        String content = LlmOnce.complete(chat, ENTITY_SYSTEM, user, 2000, 0.3d, llmTimeout, llmTimeout);
        String slug = "entity-" + Digests.sha256Hex(displayName.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .substring(0, 12);
        List<String> aliases = new ArrayList<>(m.aliases(displayName));
        String category = cluster.categoryOfAny(
                m.members().stream().map(Neo4jGraphStore.DocEntityRef::name).toList());
        upsertPage(libraryId, docId, slug, displayName, "ENTITY", content, category,
                aliases, refsFromChunks(docId, rows));
    }

    /** 材料切片：按挂载顺序取前 maxChunks 片（失效 id 自然跳过）。 */
    private List<KbChunkEntity> materialChunks(List<String> chunkIds, int maxChunks) {
        List<Long> ids = new ArrayList<>();
        for (String c : chunkIds) {
            try {
                ids.add(Long.parseLong(c));
            } catch (NumberFormatException ignoreBadId) {
                // 非数字出处跳过
            }
            if (ids.size() >= maxChunks) {
                break;
            }
        }
        if (ids.isEmpty()) {
            return List.of();
        }
        try {
            return kbChunks.selectByIds(ids);
        } catch (Exception ignoreLookup) {
            return List.of();
        }
    }

    /** 拼接切片材料：每片截断、总量受限。 */
    private static String joinChunkRows(List<KbChunkEntity> rows, int perChunkChars, int totalChars) {
        StringBuilder sb = new StringBuilder();
        for (KbChunkEntity row : rows) {
            if (sb.length() >= totalChars) {
                break;
            }
            String content = row.getContent() == null ? "" : row.getContent().strip();
            sb.append("---\n").append(content, 0, Math.min(content.length(), perChunkChars)).append('\n');
        }
        return sb.toString();
    }

    /** 实体词条的 chunk 级溯源引用（对齐 WeKnora wiki_ingest_cite：词条同样可溯源）。 */
    private static List<Map<String, Object>> refsFromChunks(String docId, List<KbChunkEntity> rows) {
        List<Map<String, Object>> refs = new ArrayList<>();
        for (KbChunkEntity row : rows) {
            String content = row.getContent() == null ? "" : row.getContent().strip();
            refs.add(Map.of(
                    "docId", row.getDocumentId() == null ? docId : row.getDocumentId(),
                    "title", row.getTitle() == null ? "" : row.getTitle(),
                    "pageNo", row.getPageNo() == null ? 0 : row.getPageNo(),
                    "snippet", content.substring(0, Math.min(content.length(), 120))));
        }
        return refs;
    }

    /**
     * 概念聚类 + 别名归并（参考 WeKnora wiki_ingest_taxonomy + wiki_ingest_dedup）：
     * 1 次 LLM 调用同时完成实体语义分组与别名归并。
     *
     * @return 分类归属与别名映射；解析失败返回空结果（词条照常生成：不分组、不去重）
     */
    private ClusterResult clusterEntities(List<Neo4jGraphStore.DocEntityRef> refs) {
        if (refs.size() < 3) {
            return ClusterResult.EMPTY; // 实体太少不值得分类
        }
        StringBuilder listing = new StringBuilder();
        for (Neo4jGraphStore.DocEntityRef ref : refs) {
            listing.append("- ").append(ref.name())
                    .append("（类型：").append(ref.type().isBlank() ? "未标注" : ref.type())
                    .append(ref.description().isBlank() ? "" : "；" + ref.description())
                    .append("）\n");
        }
        try {
            String raw = LlmOnce.complete(chat, CLUSTER_SYSTEM,
                    "## 实体清单\n" + listing, 1500, 0.2d, llmTimeout, llmTimeout);
            return parseClusterResult(raw);
        } catch (Exception e) {
            log.warn("[wiki] 概念聚类/别名归并失败（词条将不分组不去重）: {}", e.toString());
            return ClusterResult.EMPTY;
        }
    }

    /** 聚类 + 别名归并的结果。 */
    private record ClusterResult(Map<String, String> categoryByEntity,
                                 Map<String, String> canonicalByEntity) {

        static final ClusterResult EMPTY = new ClusterResult(Map.of(), Map.of());

        /** 实体的规范名（无别名映射时返回自身）。 */
        String canonicalOf(String name) {
            String n = name == null ? "" : name.trim();
            return canonicalByEntity.getOrDefault(n, n);
        }

        /** 按组内任一成员名查分类。 */
        String categoryOfAny(List<String> names) {
            for (String n : names) {
                String c = categoryByEntity.get(n == null ? "" : n.trim());
                if (c != null && !c.isBlank()) {
                    return c;
                }
            }
            return "";
        }
    }

    /** 容错解析聚类输出：剥围栏 → 截取首尾括号 → categories（实体→分类）与 aliases（别名→规范名）。 */
    static ClusterResult parseClusterResult(String raw) {
        Map<String, String> categoryByEntity = new LinkedHashMap<>();
        Map<String, String> canonicalByEntity = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return new ClusterResult(categoryByEntity, canonicalByEntity);
        }
        try {
            String text = raw.strip();
            int s = text.indexOf('{');
            int e = text.lastIndexOf('}');
            if (s < 0 || e <= s) {
                return new ClusterResult(categoryByEntity, canonicalByEntity);
            }
            JsonNode root = Json.MAPPER.readTree(text.substring(s, e + 1));
            JsonNode cats = root.get("categories");
            if (cats != null && cats.isArray()) {
                for (JsonNode cat : cats) {
                    String name = cat.path("name").asText("").trim();
                    if (name.isEmpty() || name.length() > 20) {
                        continue;
                    }
                    JsonNode entities = cat.get("entities");
                    if (entities == null || !entities.isArray()) {
                        continue;
                    }
                    for (JsonNode en : entities) {
                        String entity = en.asText("").trim();
                        if (!entity.isEmpty()) {
                            categoryByEntity.putIfAbsent(entity, name);
                        }
                    }
                }
            }
            JsonNode aliasGroups = root.get("aliases");
            if (aliasGroups != null && aliasGroups.isArray()) {
                for (JsonNode group : aliasGroups) {
                    String canonical = group.path("canonical").asText("").trim();
                    if (canonical.isEmpty() || canonical.length() > 64) {
                        continue;
                    }
                    JsonNode same = group.get("same");
                    if (same == null || !same.isArray()) {
                        continue;
                    }
                    for (JsonNode en : same) {
                        String alias = en.asText("").trim();
                        if (!alias.isEmpty() && !alias.equals(canonical)) {
                            canonicalByEntity.putIfAbsent(alias, canonical);
                        }
                    }
                }
            }
        } catch (Exception brokenJson) {
            // 解析失败返回空结果
        }
        return new ClusterResult(categoryByEntity, canonicalByEntity);
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim();
    }

    // ------------------------------------------------------------- 索引 + 互链

    @Override
    public void refreshIndexAndLinks(String libraryId) {
        rebuildIndexPage(libraryId);
        List<KbWikiPageEntity> pages = wikiPages.selectByLibrary(libraryId);
        List<WikiLinkify.PageRef> refs = pages.stream()
                .map(p -> new WikiLinkify.PageRef(p.getPageId(), p.getSlug(), p.getTitle(),
                        WikiLinkify.parseAliases(p.getAliases())))
                .toList();
        for (KbWikiPageEntity page : pages) {
            List<WikiLinkify.PageRef> others = refs.stream()
                    .filter(r -> r.pageId() != page.getPageId())
                    .toList();
            String linked = WikiLinkify.link(page.getContent(), others);
            List<String> links = WikiLinkify.extractLinks(linked);
            boolean contentChanged = !linked.equals(page.getContent() == null ? "" : page.getContent());
            boolean linksChanged = !links.equals(WikiLinkify.parseAliases(page.getLinks()));
            if (contentChanged || linksChanged) {
                page.setContent(linked);
                page.setLinks(Json.toJson(links));
                if (contentChanged) {
                    wikiPages.updatePage(page.getPageId(), page.getTitle(), linked,
                            page.getAliases(), page.getLinks());
                } else {
                    wikiPages.updateLinks(page.getPageId(), page.getLinks());
                }
            }
            mirrorToVector(libraryId, page);
        }
    }

    /** 索引页：按概念分类分组列出全部页面（程序生成，无 LLM）。 */
    private void rebuildIndexPage(String libraryId) {
        List<KbWikiPageEntity> pages = wikiPages.selectByLibrary(libraryId);
        StringBuilder sb = new StringBuilder("# 百科索引\n\n")
                .append("本页由系统自动维护，当前共 ").append(pages.size()).append(" 个页面。\n");
        // 实体词条按概念分类分组（无分类的归「未分类」）
        Map<String, List<KbWikiPageEntity>> byCategory = new LinkedHashMap<>();
        for (KbWikiPageEntity p : pages) {
            if (!"ENTITY".equals(p.getPageType())) {
                continue;
            }
            byCategory.computeIfAbsent(
                    p.getCategory() == null || p.getCategory().isBlank() ? "未分类" : p.getCategory(),
                    k -> new ArrayList<>()).add(p);
        }
        for (Map.Entry<String, List<KbWikiPageEntity>> entry : byCategory.entrySet()) {
            sb.append('\n').append("## ").append(entry.getKey()).append('\n');
            for (KbWikiPageEntity p : entry.getValue()) {
                sb.append("- [[").append(p.getSlug()).append("]] ").append(p.getTitle()).append('\n');
            }
        }
        appendGroup(sb, "## 文档摘要", pages, "SUMMARY");
        String content = sb.toString();
        upsertPage(libraryId, null, "index", "百科索引", "INDEX", content, "", List.of(), List.of());
    }

    private static void appendGroup(StringBuilder sb, String heading, List<KbWikiPageEntity> pages,
                                    String type) {
        List<KbWikiPageEntity> group = pages.stream().filter(p -> type.equals(p.getPageType())).toList();
        if (group.isEmpty()) {
            return;
        }
        sb.append('\n').append(heading).append('\n');
        for (KbWikiPageEntity p : group) {
            sb.append("- [[").append(p.getSlug()).append("]] ").append(p.getTitle()).append('\n');
        }
    }

    // ------------------------------------------------------------- internals

    private void upsertPage(String libraryId, String docId, String slug, String title, String pageType,
                            String content, String category, List<String> aliases,
                            List<Map<String, Object>> sourceRefs) {
        KbWikiPageEntity page = new KbWikiPageEntity();
        page.setPageId(leaf.nextId("kb_wiki_page"));
        page.setLibraryId(libraryId);
        page.setDocId(docId);
        page.setSlug(slug);
        page.setTitle(title);
        page.setPageType(pageType);
        page.setCategory(category == null ? "" : category);
        page.setContent(content);
        page.setAliases(Json.toJson(aliases));
        page.setSourceRefs(Json.toJson(sourceRefs));
        page.setLinks(Json.toJson(WikiLinkify.extractLinks(content)));
        page.setVersion(1);
        page.setStatus("PUBLISHED");
        wikiPages.upsertPage(page);
    }

    /** 页面向量镜像（best-effort，失败仅告警）。 */
    private void mirrorToVector(String libraryId, KbWikiPageEntity page) {
        try {
            wikiVectors.replacePage(page.getPageId(), libraryId, page.getDocId(),
                    page.getTitle(), page.getPageType(), page.getContent() == null ? "" : page.getContent());
        } catch (Exception e) {
            log.warn("[wiki] 页面向量镜像失败 {}: {}", page.getPageId(), e.toString());
        }
    }

    /** 溯源引用：[{docId,title,pageNo,snippet}]。 */
    private static List<Map<String, Object>> sourceRefs(String docId, List<KbChunkItemVO> chunks) {
        List<Map<String, Object>> refs = new ArrayList<>();
        for (KbChunkItemVO c : chunks) {
            String content = c.content() == null ? "" : c.content().strip();
            refs.add(Map.of(
                    "docId", docId,
                    "title", c.title() == null ? "" : c.title(),
                    "pageNo", c.pageNo() == null ? 0 : c.pageNo(),
                    "snippet", content.substring(0, Math.min(content.length(), 120))));
        }
        return refs;
    }

    private static String joinChunks(List<KbChunkItemVO> chunks, int maxChars) {
        StringBuilder sb = new StringBuilder();
        for (KbChunkItemVO c : chunks) {
            if (sb.length() >= maxChars) {
                break;
            }
            String content = c.content() == null ? "" : c.content().strip();
            sb.append("---\n").append(content, 0, Math.min(content.length(), 900)).append('\n');
        }
        return sb.toString();
    }

    @Override
    public void afterManualEdit(String libraryId, KbWikiPageEntity page) {
        page.setLinks(Json.toJson(WikiLinkify.extractLinks(page.getContent())));
        wikiPages.updatePage(page.getPageId(), page.getTitle(), page.getContent(),
                page.getAliases(), page.getLinks());
        mirrorToVector(libraryId, page);
    }

    @Override
    public void deletePage(KbWikiPageEntity page) {
        wikiPages.deleteById(page.getPageId());
        wikiVectors.removeByPage(page.getPageId());
    }
}
