package com.hiox.storage.vector;

import java.util.Collection;

/**
 * FAQ 条目类型化过滤条件（替代底层向量库的表达式语言，全部字段可空、可组合）。
 * 构造用静态工厂：{@link #byId(Long)} / {@link #byIds(Collection)} / {@link #textLike(String)}。
 *
 * <pre>
 *   id            按自增主键精确匹配（编辑删旧/启停/单条删除）
 *   ids           按主键批量匹配（批量删除）
 *   sourceEquals  source 精确等于（manual 去重）
 *   questionEquals question 精确等于（manual 去重，与 sourceEquals 组合）
 *   textLike      question/answer 模糊匹配（后台列表搜索）
 * </pre>
 */
public record FaqFilter(Long id, Collection<Long> ids, String sourceEquals,
                        String questionEquals, String textLike) {

    public static FaqFilter byId(Long id) {
        return new FaqFilter(id, null, null, null, null);
    }

    public static FaqFilter byIds(Collection<Long> ids) {
        return new FaqFilter(null, ids, null, null, null);
    }

    /** 按 source 精确匹配（ingest 幂等删旧）。 */
    public static FaqFilter bySource(String source) {
        return new FaqFilter(null, null, source, null, null);
    }

    /** manual 条目去重：source + question 精确组合。 */
    public static FaqFilter sourceQuestion(String source, String question) {
        return new FaqFilter(null, null, source, question, null);
    }

    public static FaqFilter textLike(String text) {
        return new FaqFilter(null, null, null, null, text);
    }

    /** 空过滤（列出全部）。 */
    public static FaqFilter all() {
        return new FaqFilter(null, null, null, null, null);
    }
}
