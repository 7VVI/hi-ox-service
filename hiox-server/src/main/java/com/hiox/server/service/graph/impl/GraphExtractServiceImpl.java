package com.hiox.server.service.graph.impl;

import com.hiox.model.chat.ChatModelClient;
import com.hiox.server.service.graph.GraphExtractService;
import com.hiox.server.service.graph.Ontology;
import com.hiox.server.service.support.LlmOnce;
import com.hiox.storage.graph.Neo4jGraphStore;
import com.hiox.storage.mysql.entity.KbDocumentEntity;
import com.hiox.storage.mysql.mapper.KbChunkMapper;
import com.hiox.storage.mysql.vo.KbChunkItemVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * 知识图谱抽取服务实现：单文档「切片 → LLM 抽实体关系 → 本体校验 → 写图」。
 */
@Service
public class GraphExtractServiceImpl implements GraphExtractService {

    private static final Logger log = LoggerFactory.getLogger(GraphExtractServiceImpl.class);

    private static final String SYSTEM_PROMPT = """
            你是知识图谱构建专家。从给定文本中抽取实体和关系，严格只输出一个 JSON 对象，\
            不要代码围栏，不要任何解释。规则：
            1. 实体 type 和关系 type 只能从给定清单中选择；
            2. 关系的 source/target 必须等于本次抽取的某个实体的 name（原文写法）；
            3. 实体 name 使用文本中的原文名称，description 用一句话概括；
            4. 只抽取文本明确支持的事实，不要推测和脑补；
            5. 文本没有可抽取内容时输出 {"entities":[],"relations":[]}。""";

    private final ChatModelClient chat;
    private final Neo4jGraphStore store;
    private final KbChunkMapper chunks;
    private final int concurrency;
    private final int maxChunksPerDoc;
    private final Duration llmTimeout;

    public GraphExtractServiceImpl(ChatModelClient chat, Neo4jGraphStore store, KbChunkMapper chunks,
                                   @Value("${hiox.graph.extract.concurrency:2}") int concurrency,
                                   @Value("${hiox.graph.extract.max-chunks-per-doc:200}") int maxChunksPerDoc,
                                   @Value("${hiox.graph.extract.llm-timeout-seconds:60}") long llmTimeoutSeconds) {
        this.chat = chat;
        this.store = store;
        this.chunks = chunks;
        this.concurrency = Math.max(1, concurrency);
        this.maxChunksPerDoc = Math.max(1, maxChunksPerDoc);
        this.llmTimeout = Duration.ofSeconds(llmTimeoutSeconds);
    }

    @Override
    public int extractDocument(KbDocumentEntity doc, Ontology ontology) throws Exception {
        String libraryId = doc.getLibraryId();
        String docId = doc.getDocId();
        List<KbChunkItemVO> chunkList = chunks.selectByDocument(docId, "", maxChunksPerDoc, 0);
        if (chunkList.isEmpty()) {
            log.info("[graph-extract] {} 无切片可抽取，直接完成", docId);
            return 0;
        }
        final Ontology effective;
        if (ontology != null) {
            effective = ontology;
        } else {
            // 未配置本体：采样文档头部内容识别最合适的内置模板（技术文档/测绘/售后/通用）
            StringBuilder sample = new StringBuilder();
            for (KbChunkItemVO c : chunkList) {
                if (sample.length() >= 2000) {
                    break;
                }
                sample.append(c.content() == null ? "" : c.content()).append('\n');
            }
            Ontology.Preset picked = Ontology.detectPreset(sample.toString());
            effective = picked.ontology();
            log.info("[graph-extract] {} 未配置本体，自动识别模板：{}", docId, picked.name());
        }
        Semaphore gate = new Semaphore(concurrency);
        List<CompletableFuture<List<Neo4jGraphStore.GraphTriple>>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (KbChunkItemVO chunk : chunkList) {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        gate.acquire();
                        return extractChunk(effective, chunk);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted", ie);
                    } catch (Exception chunkFailed) {
                        // 单切片失败不放弃整文档：记告警继续（图谱是渐进产物，允许稀疏）
                        log.warn("[graph-extract] {} 切片 {} 抽取失败（跳过）: {}",
                                docId, chunk.chunkId(), chunkFailed.toString());
                        return List.of();
                    } finally {
                        gate.release();
                    }
                }, pool));
            }
            List<Neo4jGraphStore.GraphTriple> all = new ArrayList<>();
            for (var f : futures) {
                try {
                    all.addAll(f.get());
                } catch (ExecutionException ee) {
                    throw ee.getCause() instanceof Exception e ? e : new IllegalStateException(ee.getCause());
                }
            }
            if (all.isEmpty()) {
                log.info("[graph-extract] {} 抽取完成但无有效三元组（{} 切片）", docId, chunkList.size());
                return 0;
            }
            store.mergeGraph(libraryId, docId, all);
            log.info("[graph-extract] {} 完成：{} 切片 → {} 三元组", docId, chunkList.size(), all.size());
            return all.size();
        }
    }

    /** 单切片抽取：LLM → 容错解析（失败重试一次）→ 本体校验。 */
    private List<Neo4jGraphStore.GraphTriple> extractChunk(Ontology ontology, KbChunkItemVO chunk)
            throws Exception {
        String user = GraphExtractService.buildPrompt(ontology, chunk);
        for (int attempt = 1; attempt <= 2; attempt++) {
            String raw = LlmOnce.complete(chat, SYSTEM_PROMPT, user, 1500, 0.2d, llmTimeout, llmTimeout);
            ParsedGraph parsed = GraphExtractService.parseGraph(raw);
            if (parsed != null) {
                return GraphExtractService.validate(parsed, ontology, String.valueOf(chunk.chunkId()));
            }
            log.debug("[graph-extract] 切片 {} 第 {} 次 JSON 解析失败重试", chunk.chunkId(), attempt);
        }
        return List.of(); // 两次解析都失败：按"无产物"跳过，不中断整文档
    }

    private static String clamp(String s, int max) {
        String t = s == null ? "" : s.strip();
        return t.length() <= max ? t : t.substring(0, max);
    }

    @Override
    public String suggestOntology(List<String> sampleTexts) throws Exception {
        StringBuilder corpus = new StringBuilder();
        for (String t : sampleTexts) {
            if (corpus.length() > 9000) {
                break;
            }
            corpus.append("---\n").append(clamp(t, 1500)).append('\n');
        }
        String system = """
                你是知识建模专家。阅读给定领域文本样本，设计一个用于知识图谱抽取的本体：\
                6~10 个实体类型（含描述，关键类型给 1~3 个属性定义）、6~10 个关系类型\
                （含描述与 source/target 实体类型，必须引用你定义的实体类型名）。\
                严格只输出 JSON：{"entityTypes":[{"name":"","description":"",\
                "properties":[{"name":"","description":""}]}],\
                "relationTypes":[{"name":"","description":"","source":"","target":""}]}""";
        String user = "## 领域文本样本\n" + corpus;
        String raw = LlmOnce.complete(chat, system, user, 2000, 0.3d, llmTimeout, llmTimeout);
        ParsedGraph sanity = GraphExtractService.parseGraph(raw);
        if (sanity == null) {
            // 本体建议失败不算致命：仍然返回原文让前端人工修
            return raw;
        }
        return raw.strip();
    }
}
