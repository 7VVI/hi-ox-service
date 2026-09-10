package com.hiox.agent.loop;

import com.hiox.agent.dto.ClarifyOption;
import com.hiox.agent.session.ClarifyPending;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.session.SlotMemory;
import com.hiox.common.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 澄清职责收口（单一职责）：
 * <ul>
 *   <li>{@link #parseAskArgs}：ask_clarify 工具参数 → 挂起的澄清请求，
 *       并过滤"其他/不确定"类兜底选项（澄清界面自带自由输入行，兜底项与之重复）；</li>
 *   <li>{@link #resolveAnswer}：把用户的澄清应答（点选/自由输入）合并为下一轮查询文本。</li>
 * </ul>
 */
final class ClarifySupport {

    private static final Logger log = LoggerFactory.getLogger(ClarifySupport.class);

    /** 兜底选项特征：澄清界面自带自由输入行，"其他/不确定"类选项与之重复。 */
    private static final Pattern CATCHALL_OPTION = Pattern.compile(
            "其他|其它|不确定|不知道|other|unknown|not\\s*sure", Pattern.CASE_INSENSITIVE);

    ClarifyPending parseAskArgs(String argsJson) {
        List<ClarifyOption> options = new ArrayList<>();
        String question = "能否具体说明一下您的问题？";
        try {
            var root = Json.MAPPER.readTree(argsJson == null || argsJson.isBlank() ? "{}" : argsJson);
            question = root.path("question").asText(question);
            int i = 1;
            for (var o : root.path("options")) {
                String label = o.path("label").asText("");
                if (CATCHALL_OPTION.matcher(label).find()) {
                    log.info("[clarify] 丢弃澄清兜底选项 '{}'（自由输入行已覆盖）", label);
                    continue;
                }
                options.add(new ClarifyOption(
                        o.path("id").asText(String.valueOf(i)),
                        label,
                        o.hasNonNull("hint") ? o.get("hint").asText() : null));
                i++;
            }
        } catch (Exception e) {
            log.warn("[clarify] ask_clarify 参数解析失败，使用默认话术: {}", e.toString());
        }
        return new ClarifyPending(question, options, true);
    }

    /**
     * 澄清应答解析结果：合并后的查询文本 + 回放用应答细节（非澄清应答时 details 为 null）。
     */
    record Answer(String query, com.hiox.agent.event.AgentEvent.ClarifyAnswered details) {
    }

    /** 点选选项 → 标签(说明)+补充文本；自由输入 → 原文；非澄清应答 → 原文透传。 */
    Answer resolve(SessionState state, UserInput input) {
        if (input.kind() != UserInput.Kind.CLARIFY_ANSWER || state.pendingClarify() == null) {
            return new Answer(input.text(), null);
        }
        var pending = state.pendingClarify();
        state.setPendingClarify(null);
        if (input.clarifyOptionId() != null) {
            var chosen = pending.options().stream()
                    .filter(o -> o.id().equals(input.clarifyOptionId()))
                    .findFirst();
            if (chosen.isPresent()) {
                String label = chosen.get().label();
                String hint = chosen.get().hint();
                state.slots().put(SlotMemory.PENDING_TOPIC, label);
                String query = label + (hint == null || hint.isBlank() ? "" : " (" + hint + ")");
                String extra = input.text() == null || input.text().isBlank() ? null : input.text().strip();
                if (extra != null) {
                    query += "\n补充：" + extra;
                }
                return new Answer(query, new com.hiox.agent.event.AgentEvent.ClarifyAnswered(
                        pending.question(), chosen.get().id(), label, extra));
            }
        }
        String raw = input.text() == null ? "" : input.text();
        return new Answer(raw, new com.hiox.agent.event.AgentEvent.ClarifyAnswered(
                pending.question(), null, null, raw.isBlank() ? null : raw));
    }
}
