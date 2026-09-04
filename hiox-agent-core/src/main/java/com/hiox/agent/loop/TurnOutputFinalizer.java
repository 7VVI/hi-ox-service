package com.hiox.agent.loop;

import com.hiox.agent.dto.Attachment;
import com.hiox.agent.dto.Citation;
import com.hiox.agent.event.AgentEvent;
import com.hiox.agent.event.EventChannel;
import com.hiox.agent.finalize.PlaceholderResolver;
import com.hiox.agent.kernel.ExtensionRegistry;
import com.hiox.agent.pipeline.PreprocessContext;
import com.hiox.agent.session.SessionState;
import com.hiox.agent.session.SlotMemory;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 回合输出定稿（单一职责）：
 * <ul>
 *   <li>占位符 → 白名单附件（经 {@link PlaceholderResolver}），并记忆实体槽位；</li>
 *   <li>预取证据 → 引用清单（[E#] 编号与文本内标注对应）。</li>
 * </ul>
 * 架构 §12 防幻觉核心：附件只允许引用白名单库内实体，杜绝外链幻觉。
 */
final class TurnOutputFinalizer {

    /** 【产品:P102】【文档:D55】 等富媒体占位符。 */
    private static final Pattern PLACEHOLDER =
            Pattern.compile("【(产品|文档|图片|链接)\\s*[:：]\\s*([A-Za-z0-9_-]+)】");

    private final ExtensionRegistry registry;
    private final EventChannel events;

    TurnOutputFinalizer(ExtensionRegistry registry, EventChannel events) {
        this.registry = registry;
        this.events = events;
    }

    void finalizeOutput(SessionState state, String answer, PreprocessContext pc) {
        String sid = state.id();
        List<Attachment> resolved = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(answer);
        while (m.find()) {
            String prefix = m.group(1);
            String id = m.group(2);
            for (PlaceholderResolver r : registry.all(PlaceholderResolver.class)) {
                if (!r.prefix().equals(prefix)) {
                    continue;
                }
                r.resolve(id).ifPresent(att -> {
                    resolved.add(att);
                    rememberEntity(state, att);
                });
            }
        }
        if (!resolved.isEmpty()) {
            events.dispatch(sid, new AgentEvent.AttachmentPushed(List.copyOf(resolved)));
        }
        if (!pc.evidence().isEmpty()) {
            List<Citation> refs = new ArrayList<>();
            for (int i = 0; i < pc.evidence().size(); i++) {
                var e = pc.evidence().get(i);
                refs.add(new Citation(i + 1, e.docId(), e.title(), e.pageNo(),
                        ellipsis(e.snippet(), 160)));
            }
            events.dispatch(sid, new AgentEvent.CitationListed(refs));
        }
    }

    /** 实体槽位记忆：附件引用的产品/文档写入会话槽位，供后续轮指代消解。 */
    static void rememberEntity(SessionState state, Attachment att) {
        if (att.assetRef().startsWith("product:")) {
            state.slots().put(SlotMemory.LAST_PRODUCT_SKU, att.assetRef().substring("product:".length()));
            state.slots().put(SlotMemory.LAST_PRODUCT_NAME, att.title());
        } else if (att.assetRef().startsWith("doc:")) {
            state.slots().put(SlotMemory.LAST_DOC_ID, att.assetRef().substring("doc:".length()));
        }
    }

    private static String ellipsis(String s, int max) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
