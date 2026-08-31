package com.hiox.agent.context;

import com.hiox.agent.session.SessionState;

import java.util.ArrayList;
import java.util.List;

/**
 * 上下文组装 + 预算裁剪（CompactPolicy 的 P0 落地形态）。
 *
 * 组装顺序：system(身份+槽位+摘要+近期原文+证据) → 近期历史对 → 本轮用户消息。
 * 预算策略（估 token 超 budget*0.8 时递进裁剪）：
 *   1) 丢弃最老历史对；2) 截断每条证据到 300 字；3) 去掉尾部证据。
 * P1 演进：超预算的老轮次改为"小模型事实清单摘要"写入 rollingSummary（接口已预留）。
 */
public final class ContextAssembler {

    private final int inputTokenBudget;

    public ContextAssembler(int inputTokenBudget) {
        this.inputTokenBudget = inputTokenBudget > 0 ? inputTokenBudget : 24_000;
    }

    public record Assembled(com.hiox.model.chat.ChatMessage system,
                            List<com.hiox.model.chat.ChatMessage> historyMessages,
                            com.hiox.model.chat.ChatMessage userTurn,
                            int estimatedTokens) {
        public List<com.hiox.model.chat.ChatMessage> toRequest() {
            var all = new ArrayList<com.hiox.model.chat.ChatMessage>();
            all.add(system);
            all.addAll(historyMessages);
            all.add(userTurn);
            return all;
        }
    }

    public Assembled assemble(SessionState session, String systemPromptText,
                              java.util.List<String> evidenceTexts,
                              String currentQuery,
                              java.util.List<String> imageUrls) {
        // ---- 证据文本随预算收缩
        var ev = new ArrayList<>(evidenceTexts);
        // ---- 初始历史对数量：从最近往前放，预算不够就砍最老
        int maxPairs = session.history().size();

        List<com.hiox.model.chat.ChatMessage> history = buildHistory(session, maxPairs);
        var userMsg = (imageUrls == null || imageUrls.isEmpty())
                ? com.hiox.model.chat.ChatMessage.user(currentQuery)
                : com.hiox.model.chat.ChatMessage.userWithImage(currentQuery, imageUrls);

        int total = estimateTotal(systemPromptText, ev, history, userMsg);
        while (total > inputTokenBudget * 0.8 && !history.isEmpty()) {
            history.remove(0); // 最老 pair 的用户侧消息先出列；成对性由 next 判断处理
            if (!history.isEmpty() && history.get(0).role() == com.hiox.model.chat.ChatMessage.Role.ASSISTANT) {
                history.remove(0);
            }
            total = estimateTotal(systemPromptText, ev, history, userMsg);
        }
        while (total > inputTokenBudget * 0.8 && !ev.isEmpty()) {
            int last = ev.size() - 1;
            ev.set(last, shrink(ev.get(last)));
            total = estimateTotal(systemPromptText, ev, history, userMsg);
        }
        if (total > inputTokenBudget) {
            // 最后手段：证据全弃，保住问答骨架
            total -= ev.stream().mapToInt(TokenEstimator::estimate).sum();
            ev.clear();
        }

        var enrichedSystem = new StringBuilder(systemPromptText);
        for (int i = 0; i < ev.size(); i++) {
            enrichedSystem.append("\n[CTX-E").append(i + 1).append("] ").append(ev.get(i));
        }
        var system = com.hiox.model.chat.ChatMessage.system(enrichedSystem.toString());
        return new Assembled(system, List.copyOf(history), userMsg, total);
    }

    private List<com.hiox.model.chat.ChatMessage> buildHistory(SessionState s, int pairs) {
        var out = new ArrayList<com.hiox.model.chat.ChatMessage>();
        var list = s.history().stream().toList();
        int from = Math.max(0, list.size() - pairs);
        for (int i = from; i < list.size(); i++) {
            var t = list.get(i);
            out.add(com.hiox.model.chat.ChatMessage.user(t.userPreview()));
            out.add(com.hiox.model.chat.ChatMessage.assistant(t.assistantDigest()));
        }
        return out;
    }

    private int estimateTotal(String sys, List<String> ev,
                              List<com.hiox.model.chat.ChatMessage> hist,
                              com.hiox.model.chat.ChatMessage user) {
        int n = TokenEstimator.estimate(sys);
        for (String e : ev) {
            n += TokenEstimator.estimate(e);
        }
        for (var m : hist) {
            n += TokenEstimator.estimate(m.safeText());
        }
        n += TokenEstimator.estimate(user.safeText());
        return n;
    }

    private static String shrink(String s) {
        return s.length() <= 300 ? s : s.substring(0, 300) + "…";
    }
}
