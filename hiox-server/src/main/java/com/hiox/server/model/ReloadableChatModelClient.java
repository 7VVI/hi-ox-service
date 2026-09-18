package com.hiox.server.model;

import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.ModelDescriptor;

import java.time.Duration;

/**
 * 可热替换的模型客户端代理：后台保存模型配置后原子 swap 委托，
 * 进行中的回合继续用旧链跑完，新回合立即走新链。
 */
public final class ReloadableChatModelClient implements ChatModelClient {

    private volatile ChatModelClient delegate;

    public ReloadableChatModelClient(ChatModelClient initial) {
        this.delegate = initial;
    }

    /** 原子替换底层链（旧链进行中的流不受影响）。 */
    public synchronized void swap(ChatModelClient next) {
        this.delegate = next;
    }

    public ChatModelClient current() {
        return delegate;
    }

    @Override
    public ModelDescriptor descriptor() {
        return delegate.descriptor();
    }

    @Override
    public int contextWindow() {
        return delegate.contextWindow();
    }

    @Override
    public ChatCallHandle stream(ChatRequest request, Duration timeout, ChatStreamHandler handler) {
        return delegate.stream(request, timeout, handler);
    }

    @Override
    public String toString() {
        return "Reloadable(" + delegate + ")";
    }
}
