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
            你是百科编辑。基于给定材料为设备/产品文档撰写一篇 Markdown 百科摘要页：\
            ## 概述（2~3 句话）+ ## 关键要点（分点列出参数、步骤、注意事项等事实）\
            + ## 相关主题（列出材料中出现的其他主题名，每行一个）。\
            只使用材料中的事实，不要编造；语言简洁，直接输出 Markdown。""";

    private static final String ENTITY_SYSTEM = """
            你是百科编辑。基于给定材料为某个实体撰写一篇 Markdown 百科词条：\
            ## 概述（这是什么）+ ## 要点（属性/参数/相关操作/相关故障等，分点）\
            + ## 关联（材料中与该实体相关的其他事物，每行一个）。\
            只使用材料中的事实，不要编造；直接输出 Markdown。""";

    private static final String CLUSTER_SYSTEM = """
            你是知识架构师。给定一组从文档中抽取的实体（名称+类型+描述），为它们设计一个简洁的\
            概念分类体系（参考文档主题，如：性能指标/系统表/故障诊断/操作配置/架构概念）。要求：\
            3~8 个分类，每个分类名 2~6 个字；每个实体归入恰好一个分类；不要造出只含一个冷门实体的碎片分类。\
            严格只输出 JSON：{"categories":[{"name":"分类名","entities":["实体名","实体名"]}]};
            无法归类的实体名不要出现。""";

    private static final int SUMMARY_CHUNKS = 30;
    private static final int MATERIAL_CHARS = 12000;
    private static final int ENTITY_CHUNKS = 3;
    private static final int ENTITY_CHUNK_CHARS = 800;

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
        // 重建语义：清掉该文档旧派生页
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
                // 概念聚类（1 次 LLM）：词条按语义分类归组，供树视图形成「文档 → 概念分类 → 词条」层级；
                // 聚类失败只影响分组（词条照常生成、category 留空），不阻塞生成链路
                Map<String, String> categoryOf = clusterEntities(refs);
                for (Neo4jGraphStore.DocEntityRef ref : refs) {
                    try {
                        generateEntityPage(libraryId, docId, ref, categoryOf.getOrDefault(norm(ref.name()), ""));
                        generated++;
                    } catch (Exception perEntity) {
                        log.warn("[wiki] {} 实体词条 {} 生成失败（跳过）: {}",
                                docId, ref.name(), perEntity.toString());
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

    /** 单个实体的词条页：实体描述 + 挂载切片 → LLM 词条；category 为概念聚类归属。 */
    private void generateEntityPage(String libraryId, String docId,
                                    Neo4jGraphStore.DocEntityRef ref, String category) throws Exception {
        String material = entityMaterial(ref);
        String user = "## 实体\n名称：" + ref.name() + "\n类型：" + ref.type()
                + (ref.description().isBlank() ? "" : "\n描述：" + ref.description())
                + "\n\n## 材料\n" + material;
        String content = LlmOnce.complete(chat, ENTITY_SYSTEM, user, 1500, 0.3d, llmTimeout, llmTimeout);
        String slug = "entity-" + Digests.sha256Hex(ref.name().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .substring(0, 12);
        upsertPage(libraryId, docId, slug, ref.name(), "ENTITY", content, category,
                ref.name().isBlank() ? List.of() : List.of(ref.name()), List.of());
    }

    /** 实体材料：实体挂载的前几个切片截断拼接。 */
    private String entityMaterial(Neo4jGraphStore.DocEntityRef ref) {
        List<Long> ids = new ArrayList<>();
        for (String c : ref.chunks()) {
            try {
                ids.add(Long.parseLong(c));
            } catch (NumberFormatException ignoreBadId) {
                // 非数字出处跳过
            }
            if (ids.size() >= ENTITY_CHUNKS) {
                break;
            }
        }
        if (ids.isEmpty()) {
            return "（无直接材料）";
        }
        StringBuilder sb = new StringBuilder();
        try {
            for (KbChunkEntity row : kbChunks.selectByIds(ids)) {
                String content = row.getContent() == null ? "" : row.getContent();
                if (sb.length() >= ENTITY_CHUNKS * ENTITY_CHUNK_CHARS) {
                    break;
                }
                sb.append("---\n").append(content, 0, Math.min(content.length(), ENTITY_CHUNK_CHARS))
                        .append('\n');
            }
        } catch (Exception ignoreLookup) {
            // 切片回查失败按无材料处理
        }
        return sb.isEmpty() ? "（无直接材料）" : sb.toString();
    }

    /**
     * 概念聚类（参考 WeKnora wiki_ingest_taxonomy）：1 次 LLM 调用把本批实体归入语义分类。
     *
     * @return 实体名（trim 后）→ 分类名；解析失败返回空 Map（词条 category 留空，树退化为二级）
     */
    private Map<String, String> clusterEntities(List<Neo4jGraphStore.DocEntityRef> refs) {
        if (refs.size() < 3) {
            return Map.of(); // 实体太少不值得分类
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
                    "## 实体清单\n" + listing, 1200, 0.2d, llmTimeout, llmTimeout);
            return parseClusters(raw);
        } catch (Exception e) {
            log.warn("[wiki] 概念聚类失败（词条将不分组）: {}", e.toString());
            return Map.of();
        }
    }

    /** 容错解析聚类输出：剥围栏 → 截取首尾括号 → 实体名（trim）→ 分类名。 */
    static Map<String, String> parseClusters(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        try {
            String text = raw.strip();
            int s = text.indexOf('{');
            int e = text.lastIndexOf('}');
            if (s < 0 || e <= s) {
                return out;
            }
            JsonNode root = Json.MAPPER.readTree(text.substring(s, e + 1));
            JsonNode cats = root.get("categories");
            if (cats == null || !cats.isArray()) {
                return out;
            }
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
                        out.putIfAbsent(entity, name); // 首个分类优先，避免重复归属
                    }
                }
            }
        } catch (Exception brokenJson) {
            return Map.of();
        }
        return out;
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
