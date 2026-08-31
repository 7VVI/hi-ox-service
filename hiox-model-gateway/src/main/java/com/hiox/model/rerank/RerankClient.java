package com.hiox.model.rerank;

import java.util.List;

/**
 * 重排 SPI：对召回的候选块按与 query 的相关性重新打分。
 * 可接 bge-reranker 类 HTTP 服务；不可用时用 noop() 保序降级。
 */
public interface RerankClient {

    /** @return 与 docs 等长的分数数组，分数越高越相关 */
    double[] rerank(String query, List<String> docs);

    static RerankClient noop() {
        return (query, docs) -> {
            double[] scores = new double[docs.size()];
            for (int i = 0; i < scores.length; i++) {
                scores[i] = -i; // 保持入参顺序（前面的分数高）
            }
            return scores;
        };
    }
}
