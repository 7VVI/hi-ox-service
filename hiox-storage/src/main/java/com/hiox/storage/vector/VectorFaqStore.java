package com.hiox.storage.vector;

import com.hiox.rag.faq.FaqEntry;

import java.util.List;

/**
 * FAQ 问答对向量存储 SPI（question 向量化 + 标量字段过滤）。
 *
 * <p>FAQ 的事实源只在本存储（无 MySQL 镜像），切换实现（milvus/pgvector）后
 * 存量 FAQ 不会自动跟随，需重新导入。</p>
 *
 * <p>约定：score 统一 0~1 归一相似度；实现类的 {@code available()} 为「配置就绪」判断
 * （不探活），{@code count()} 才做真连（失败返回 -1）。</p>
 */
public interface VectorFaqStore {

    /** host/连接与嵌入服务均已配置才可用。 */
    boolean available();

    /** 实现类型标识（"milvus" / "pgvector"），供概览页展示。 */
    String type();

    /** 幂等初始化（建表/集合、索引、加载；进程内只跑一次）。 */
    void ensureCollection();

    /** 幂等灌入一个来源文档：按 source 删旧后写入；返回入库条数。 */
    int ingest(String source, List<FaqEntry> entries);

    /** 向量检索（只命中 enabled=1 的问答）；失败返回空列表。 */
    List<FaqHit> search(String query, int topK, long budgetMs);

    /** 带启停状态的单条插入；返回自增主键（未取回返回 -1）。 */
    long insertEntry(FaqEntry entry, boolean enabled);

    /** 后台列表：按类型化过滤列出条目（id 倒序 = 最新在前）；失败返回空列表。 */
    List<FaqRow> listEntries(FaqFilter filter, int limit);

    /** 按类型化过滤删除；返回删除计数（无法回传时成功即 1，失败 -1）。 */
    long delete(FaqFilter filter);

    /** 尽力而为的手动落盘（Milvus flush 语义；pgvector 等事务型实现为空操作）。 */
    void flushBestEffort();

    /** 问答对数量（运维/对账用）；失败返回 -1。 */
    long count();

    /** 存储自述（诊断用）。 */
    String describe();

    /** 后台管理条目（列表视图）；id 为向量库自增主键，enabled 为启停状态。 */
    record FaqRow(long id, String question, String answer, String source,
                  String category, String productLine, String problemType, boolean enabled) {
    }

    /** FAQ 命中：问/答/来源/分类 + 0~1 归一相似度。 */
    record FaqHit(String question, String answer, String source, String category, float score) {
    }
}
