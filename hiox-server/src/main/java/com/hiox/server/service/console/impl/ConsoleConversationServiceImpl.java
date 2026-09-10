package com.hiox.server.service.console.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hiox.agent.rollout.RolloutStore;
import com.hiox.common.Json;
import com.hiox.common.response.PageResult;
import com.hiox.storage.mysql.vo.ConversationDetailVO;
import com.hiox.storage.mysql.vo.ConversationRowVO;
import com.hiox.storage.mysql.vo.EventReplayVO;
import com.hiox.storage.mysql.vo.EventRowVO;
import com.hiox.storage.mysql.vo.TurnRowVO;
import com.hiox.server.service.console.ConsoleConversationService;
import com.hiox.storage.mysql.mapper.ConsoleQueryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 对话审计服务实现。
 * 数据库降级策略：分页/详情查询失败时返回 unavailable 标记的空结果（展示层提示），
 * 不向上抛异常——审计是旁路功能，不允许拖垮控制台。
 */
@Service
public class ConsoleConversationServiceImpl implements ConsoleConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleConversationServiceImpl.class);

    private final ConsoleQueryMapper consoleQuery;
    private final RolloutStore rollouts;
    private final com.hiox.storage.mysql.mapper.TurnSpanMapper spansMapper;

    public ConsoleConversationServiceImpl(ConsoleQueryMapper consoleQuery, RolloutStore rollouts,
                                          com.hiox.storage.mysql.mapper.TurnSpanMapper spansMapper) {
        this.consoleQuery = consoleQuery;
        this.rollouts = rollouts;
        this.spansMapper = spansMapper;
    }

    @Override
    public PageResult<ConversationRowVO> page(String query, String startDate, String endDate, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        int safePage = Math.max(page, 1);
        String q = query == null ? "" : query.trim();
        String sd = dateOrNull(startDate);
        String ed = dateOrNull(endDate);
        try {
            // 分页（count + LIMIT）由 MyBatis-Plus 分页插件物理执行
            Page<ConversationRowVO> p = new Page<>(safePage, safeSize);
            IPage<ConversationRowVO> result = consoleQuery.selectConversationPage(p, q, sd, ed);
            return PageResult.of(result.getTotal(), result.getRecords());
        } catch (Exception dbDown) {
            log.warn("[console] 会话分页查询失败: {}", dbDown.toString());
            return PageResult.of(-1, List.of());
        }
    }

    /** 仅接受 YYYY-MM-DD，其余视为不限。 */
    private String dateOrNull(String value) {
        if (value == null) return "";
        String v = value.trim();
        return v.matches("\\d{4}-\\d{2}-\\d{2}") ? v : "";
    }

    @Override
    public ConversationDetailVO detail(String conversationId) {
        try {
            List<TurnRowVO> turns = consoleQuery.selectTurnsAsc(conversationId);
            return new ConversationDetailVO(conversationId, false, turns);
        } catch (Exception dbDown) {
            log.warn("[console] 会话详情查询失败: {}", dbDown.toString());
            return new ConversationDetailVO(conversationId, true, List.of());
        }
    }

    @Override
    public void delete(String conversationId) {
        consoleQuery.deleteConversation(conversationId);
    }

    @Override
    public List<com.hiox.storage.mysql.vo.TurnSpanVO> spans(String conversationId) {
        try {
            return spansMapper.selectByConversation(conversationId).stream()
                    .map(r -> new com.hiox.storage.mysql.vo.TurnSpanVO(
                            r.getSpanId(), r.getTurnSeq() == null ? 0 : r.getTurnSeq(),
                            r.getParentSpanId(), r.getName(), r.getKind(),
                            r.getDurationMs() == null ? 0 : r.getDurationMs(),
                            r.getStatus(), r.getMeta()))
                    .toList();
        } catch (Exception dbDown) {
            log.warn("[console] 追踪 Span 查询失败: {}", dbDown.toString());
            return List.of();
        }
    }

    @Override
    public EventReplayVO replayEvents(String conversationId, long afterSeq, int limit) {
        var replay = rollouts.replayAfter(conversationId, afterSeq);
        // limit<=0：回放全部事件（审计默认全量，按 seq 升序 = 时间顺序）；
        // limit>0：仅取最近 limit 条（预览/续传场景）
        var trimmed = limit > 0 && replay.size() > limit
                ? replay.subList(replay.size() - limit, replay.size()) : replay;
        var formatter = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        List<EventRowVO> rows = trimmed.stream().map(ev -> {
            String json = Json.toJson(ev.payload());
            String type = "EVENT";
            try {
                var node = Json.MAPPER.readTree(json);
                type = node.path("type").asText(node.path("event").asText("EVENT"));
            } catch (Exception ignoreBadJson) {
                // 解析失败按原始文本展示
            }
            String ts = java.time.LocalDateTime.ofInstant(
                    ev.ts() == null ? java.time.Instant.now() : ev.ts(),
                    java.time.ZoneId.systemDefault()).format(formatter);
            return new EventRowVO(ev.seq(), ts, type, json);
        }).toList();
        return new EventReplayVO(rows);
    }
}
