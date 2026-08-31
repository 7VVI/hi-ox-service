package com.hiox.model.chat;

/**
 * 一次进行中的模型调用的控制句柄。
 * TurnEngine 的看门狗在回合超时会调用 close() 强制掐断底层连接，
 * 防止"无人认领"的半死连接占用资源。
 */
public interface ChatCallHandle extends AutoCloseable {

    @Override
    void close();

    static ChatCallHandle noop() {
        return () -> {
        };
    }
}
