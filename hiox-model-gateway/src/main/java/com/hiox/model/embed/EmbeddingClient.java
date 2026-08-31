package com.hiox.model.embed;

import java.util.List;

/** 文本向量化 SPI。RAG 摄取与检索共用；实现走 /embeddings 兼容协议。 */
public interface EmbeddingClient {

    float[] embed(String text);

    /** 批量接口：返回顺序与输入一致（摄取管线按批调用，减少请求数）。 */
    List<float[]> embedBatch(List<String> texts);
}
