package com.hiox.storage.vector;

import com.hiox.model.embed.EmbeddingClient;
import com.hiox.rag.Chunk;

import java.util.List;

/**
 * KB 知识块向量镜像 SPI（MySQL kb_chunk 是文本事实源，本存储可随时重建）。
 *
 * <p>支持按调用方指定的 {@link EmbeddingClient} 检索/写入——不同知识库可配不同向量模型，
 * 检索端按模型分组各搜一次再合并；embed 传 null = 用默认向量模型。</p>
 */
public interface VectorKbChunkStore {

    /** host/连接与默认嵌入服务均已配置才可用。 */
    boolean available();

    /** 幂等镜像一个文档的全部分块：按 docId 删旧 → 向量化 → 写入（失败仅告警不抛）。 */
    void replaceDocument(String docId, List<Chunk> chunkList, EmbeddingClient embed);

    /** 按文档删除向量镜像；失败仅告警。 */
    void remove(String docId);

    /**
     * 向量检索；score 为 0~1 归一相似度，失败返回空列表。
     *
     * @param embed 指定向量模型（null = 默认模型）
     */
    List<KbHit> search(String query, int topK, long budgetMs, EmbeddingClient embed);

    /** 分块数量（运维/对账用）；失败返回 -1。 */
    long count();

    /** KB 命中：文档/标题/正文/页码 + 0~1 归一相似度。 */
    record KbHit(String docId, String title, String content, Integer pageNo, float score) {
    }
}
