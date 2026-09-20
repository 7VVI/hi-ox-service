package com.hiox.model.rerank;

import java.util.List;

/**
 * 重排 SPI：对召回的候选块按与 query 的相关性重新打分。
 * 可接 bge-reranker 类 HTTP 服务（HttpRerankClient）；未配置时用 noop() 保序降级。
 */
public interface RerankClient {

    /** @return 与 docs 等长的分数数组，分数越高越相关 */
    double[] rerank(String query, List<String> docs);

    /** 是否有真实重排服务支撑；false 时调用方应跳过重排阶段（融合退化为 RRF 排序）。 */
    default boolean configured() {
        return true;
    }

    /** 保序空实现：分数按入参位次递减，保持调用方给定顺序。 */
    static RerankClient noop() {
        return new RerankClient() {
            @Override
            public double[] rerank(String query, List<String> docs) {
                double[] scores = new double[docs.size()];
                for (int i = 0; i < scores.length; i++) {
                    scores[i] = -i; // 保持入参顺序（前面的分数高）
                }
                return scores;
            }

            @Override
            public boolean configured() {
                return false;
            }
        };
    }
}
