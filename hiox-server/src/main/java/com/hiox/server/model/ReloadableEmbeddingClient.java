package com.hiox.server.model;

import com.hiox.model.embed.EmbeddingClient;

import java.util.List;

/**
 * 可热替换的向量模型客户端代理（后台保存向量模型配置后原子 swap）。
 * delegate 为 null 表示"向量模型未配置"——调用抛 IllegalStateException，
 * 由摄取管线按 best-effort 降级（与 embeddingOrNull 的 null 语义对齐）。
 */
public final class ReloadableEmbeddingClient implements EmbeddingClient {

    private volatile EmbeddingClient delegate;

    public ReloadableEmbeddingClient(EmbeddingClient initial) {
        this.delegate = initial;
    }

    public synchronized void swap(EmbeddingClient next) {
        this.delegate = next;
    }

    /** 当前是否已配置向量模型。 */
    public boolean configured() {
        return delegate != null;
    }

    private EmbeddingClient requireDelegate() {
        EmbeddingClient d = delegate;
        if (d == null) {
            throw new IllegalStateException("向量模型未配置（后台「模型管理」中启用 EMBED 配置即可）");
        }
        return d;
    }

    @Override
    public float[] embed(String text) {
        return requireDelegate().embed(text);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        return requireDelegate().embedBatch(texts);
    }

    @Override
    public String toString() {
        return "ReloadableEmbedding(" + (delegate == null ? "未配置" : "已配置") + ")";
    }
}
