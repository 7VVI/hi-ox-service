package com.hiox.server.model;

import com.hiox.model.rerank.HttpRerankClient;
import com.hiox.model.rerank.RerankClient;

import java.util.List;

/**
 * 可热替换的重排模型客户端代理（模型管理保存 Rerank 配置后原子 swap）。
 * delegate 为 null 表示"重排模型未配置"——rerankConfigured()=false，
 * 融合层据此跳过重排阶段，检索退化为 RRF 融合排序（可用但无精排）。
 */
public final class ReloadableRerankClient implements RerankClient {

    private volatile RerankClient delegate;

    public ReloadableRerankClient() {
        this.delegate = null;
    }

    public synchronized void swap(HttpRerankClient next) {
        this.delegate = next;
    }

    @Override
    public boolean configured() {
        return delegate != null;
    }

    @Override
    public double[] rerank(String query, List<String> docs) {
        RerankClient d = delegate;
        if (d == null) {
            throw new IllegalStateException("重排模型未配置（后台「模型管理」中启用 Rerank 配置即可）");
        }
        return d.rerank(query, docs);
    }

    @Override
    public String toString() {
        return "ReloadableRerank(" + (delegate == null ? "未配置" : "已配置") + ")";
    }
}
