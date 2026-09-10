package com.hiox.agent.trace;

import java.util.List;

/**
 * Span 落库出口（可观测性 SPI）：Turn 收尾时把整棵 Span 树一次性写入。
 * 内存/演示模式用 no-op 实现；生产 MySQL 实现逐条落 chat_turn_span。
 */
public interface SpanSink {

    SpanSink NOOP = (conversationId, turnSeq, spans) -> { };

    /** 落一个 Turn 的全部 Span（拍平列表，parentId 构成树）。 */
    void write(String conversationId, long turnSeq, List<Span> spans);
}
