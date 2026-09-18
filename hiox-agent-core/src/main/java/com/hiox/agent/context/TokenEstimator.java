package com.hiox.agent.context;

/** 粗粒度 Token 估算：CJK≈1 token/字，拉丁≈1/3.8。误差 ±20% 可接受（只用于预算控制）。 */
public final class TokenEstimator {

    private TokenEstimator() {
    }

    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                cjk++;
            } else {
                other++;
            }
        }
        return cjk + Math.round(other / 3.8f);
    }

    public static int estimate(java.util.List<com.hiox.model.chat.AgentMessage> messages,
                               java.util.List<com.hiox.model.chat.ToolDeclaration> tools, int imageTokens) {
        long total = 16;
        for (var message : messages) {
            total += 12L + estimate(message.safeText()) + estimate(message.toolCallId());
            total += (long) message.imageUrls().size() * imageTokens;
            for (var use : message.toolUses()) {
                total += 12L + estimate(use.id()) + estimate(use.name()) + estimate(use.argsJson());
            }
        }
        for (var tool : tools) {
            total += 24L + estimate(com.hiox.common.Json.toJson(tool));
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private static boolean isCjk(char c) {
        Character.UnicodeBlock b = Character.UnicodeBlock.of(c);
        return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || b == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                || b == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION;
    }
}
