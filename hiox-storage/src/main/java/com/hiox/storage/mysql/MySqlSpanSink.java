package com.hiox.storage.mysql;

import com.hiox.agent.trace.Span;
import com.hiox.agent.trace.SpanSink;
import com.hiox.common.Json;
import com.hiox.storage.mysql.entity.TurnSpanEntity;
import com.hiox.storage.mysql.mapper.TurnSpanMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Span 落库实现：Turn 收尾时整棵 Span 树一次性批量写入 chat_turn_span。
 * 追踪为可观测性旁路——写失败只告警，绝不影响回合闭环。
 */
public final class MySqlSpanSink implements SpanSink {

    private static final Logger log = LoggerFactory.getLogger(MySqlSpanSink.class);

    private final TurnSpanMapper spans;

    public MySqlSpanSink(TurnSpanMapper spans) {
        this.spans = spans;
    }

    @Override
    public void write(String conversationId, long turnSeq, List<Span> tree) {
        if (tree == null || tree.isEmpty()) {
            return;
        }
        try {
            List<TurnSpanEntity> rows = tree.stream().map(s -> {
                var e = new TurnSpanEntity();
                e.setSpanId(s.spanId());
                e.setConversationId(conversationId);
                e.setTurnSeq(turnSeq);
                e.setParentSpanId(s.parentId());
                e.setName(clamp(s.name(), 96));
                e.setKind(clamp(s.kind(), 16));
                e.setDurationMs(s.durationMs());
                e.setStatus(clamp(s.status(), 16));
                e.setMeta(Json.toJson(s.meta()));
                return e;
            }).toList();
            spans.insertSpans(rows);
        } catch (Exception e) {
            log.warn("[trace] 会话 {} 第 {} 轮 span 落库失败: {}", conversationId, turnSeq, e.toString());
        }
    }

    private static String clamp(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
