package com.hiox.agent.retrieve;

import java.time.Duration;
import java.util.List;

/**
 * 检索器扩展点。实现按部署形态注册：Milvus FAQ/KB 向量、MySQL FULLTEXT 关键词（store.mode=mysql）等；
 * EvidencePrefetchStep 并行调用多个 retriever 后归并去重；无可用检索器时证据为空，
 * 回合按"无相关资料"话术降级。
 *
 * 实现约定：任何失败返回空列表而不是抛异常——证据缺失允许降级，
 * 但绝不允许拖死回合（无崩溃原则）。
 */
public interface Retriever extends com.hiox.common.spi.ExtensionPoint {

    /**
     * @param query  已消解指代的完整问题
     * @param topK   期望条数
     * @param budget 单次检索时间预算；超时应尽快返回已有结果
     */
    List<RetrievedChunk> search(String query, int topK, Duration budget);

    /** 低分阈值：低于此分视为"没有有效证据"，供澄清判定使用。实现应校准到同一量纲(0~1)。 */
    default double lowScoreThreshold() {
        return 0.35d;
    }
}
