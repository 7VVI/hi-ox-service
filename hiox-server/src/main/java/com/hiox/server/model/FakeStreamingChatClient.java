package com.hiox.server.model;

import com.hiox.model.chat.ChatCallHandle;
import com.hiox.model.chat.ChatEvent;
import com.hiox.model.chat.AgentMessage;
import com.hiox.model.chat.ChatModelClient;
import com.hiox.model.chat.ChatRequest;
import com.hiox.model.chat.ChatStreamHandler;
import com.hiox.model.chat.FinishReason;
import com.hiox.model.chat.ModelDescriptor;
import com.hiox.model.chat.Usage;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.List;

/**
 * 本地演示模型（dev only）：
 * 确定性脚本——第一轮按关键词触发工具调用，第二轮输出带富媒体占位符的回答，
 * 让产品卡片/文档下载/澄清卡片的完整协议链路无需任何 API Key 即可演示。
 *
 * 逻辑刻意与真实 provider 一致地走 ChatEvent 流式回调，
 * 因而对 TurnEngine 完全不可区分。
 */
public final class FakeStreamingChatClient implements ChatModelClient {

    private static final Logger log = org.slf4j.LoggerFactory.getLogger(FakeStreamingChatClient.class);

    @Override
    public ModelDescriptor descriptor() {
        return new ModelDescriptor("haiou-demo-model", 32768, true, true,
                ModelDescriptor.CostTier.LOW, ModelDescriptor.Role.FALLBACK);
    }

    @Override
    public ChatCallHandle stream(ChatRequest request, Duration firstTokenTimeout,
                                 ChatStreamHandler handler) {
        String query = lastUserText(request);
        // 模型是否已发起过真实工具调用：看 assistant 的 tool_calls（排除引擎合成的
        // evidence_prefetch 预取存根——那是注入的证据，不代表模型已调用过）
        boolean alreadyHasToolResult = request.messages().stream()
                .filter(m -> m.role() == AgentMessage.Role.ASSISTANT && m.toolUses() != null)
                .flatMap(m -> m.toolUses().stream())
                .anyMatch(u -> !"evidence_prefetch".equals(u.name()));
        boolean alreadyClarified = request.messages().stream()
                .anyMatch(m -> m.safeText().contains("[已确认上下文]")) // placeholder guard
                || query.startsWith("("); // 澄清选项回填后带 hint

        try {
            if (!alreadyHasToolResult && wantsDocs(query)) {
                emitTool(handler, "document_delivery", "{\"keyword\":\"" + pickDocKeyword(query) + "\"}");
            } else if (!alreadyHasToolResult && wantsProduct(query)) {
                emitTool(handler, "product_catalog", "{\"sku\":\"P102\"}");
            } else if (isAmbiguous(query) && !alreadyClarified) {
                emitTool(handler, "ask_clarify", """
                        {"question":"您想了解哪类设备的安装问题？","options":[
                         {"id":"1","label":"航测无人机","hint":"HT-2000 系列"},
                         {"id":"2","label":"全站仪","hint":"TS 系列"},
                         {"id":"3","label":"RTK 接收机","hint":"R90 系列"}]}
                        """);
            } else {
                streamAnswer(handler, composeAnswer(query));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            handler.onError(e);
        }
        return ChatCallHandle.noop();
    }

    // ---------------- 行为规则 ----------------

    private static boolean wantsProduct(String q) {
        return containsAny(q, "续航", "电池", "价格", "参数", "HT-2000", "无人机",
                "RTK", "R90", "全站仪", "TS");
    }

    private static boolean wantsDocs(String q) {
        return containsAny(q, "安装", "说明书", "手册", "固件", "驱动", "下载", "资料", "升级");
    }

    private static boolean isAmbiguous(String q) {
        return q.length() <= 6 && containsAny(q, "安装", "坏了", "不对", "怎么弄", "故障");
    }

    private static boolean containsAny(String s, String... keys) {
        for (String k : keys) {
            if (s.contains(k)) {
                return true;
            }
        }
        return false;
    }

    private static String pickDocKeyword(String q) {
        if (q.contains("固件") || q.contains("升级")) {
            return "固件";
        }
        return "安装";
    }

    /** 工具观察后第二轮：综合观察文本产出最终回答（含防幻觉占位符）。 */
    private String composeAnswer(String query) {
        if (containsAny(query, "续航", "电池") || containsAny(query, "HT-2000")) {
            return "HT-2000 标配 5200mAh 智能电池，正常作业条件下续航约 45 分钟；"
                    + "抗风 5 级时续航会下降约 20%。建议低温环境作业前将电池预热到 15℃ 以上 [E1]。\n"
                    + "详细参数与购买信息：【产品:P102】";
        }
        if (query.contains("固件") || query.contains("升级") || query.contains("R90")
                || query.contains("RTK")) {
            return "R90 固件升级请务必先备份配置，再按手册步骤操作，过程中切勿断电 [E1]。";
        }
        if (query.contains("CORS") || query.contains("cors") || query.contains("账号")) {
            return "申请 CORS 账号需要营业执照、测绘资质证书和经办人身份证，发送至我们支持邮箱后 "
                    + "3 个工作日内开通 [E1]。";
        }
        if (query.contains("安装") || query.contains("说明书") || query.contains("手册")) {
            return "以 HT-2000 为例：先安装机臂并锁紧 → 接入云台与镜头 → 校准指南针，"
                    + "首飞前执行返航点标定 [E1]。";
        }
        return "您好，我是海鸥测绘智能客服小鸥。关于「" + firstN(query, 24)
                + "」，我这边整理的信息有限；您可以问我产品参数、操作方法或售后服务政策，"
                + "也可以随时说\"转人工\"获取服务热线。";
    }

    // ---------------- 流式模拟 ----------------

    private void emitTool(ChatStreamHandler h, String name, String argsJson)
            throws InterruptedException {
        log.debug("[fake-model] tool -> {}", name);
        h.onEvent(new ChatEvent.ToolCallReady(0, "call_fake_0", name, argsJson.replaceAll("\\s+", "")));
        h.onEvent(new ChatEvent.Finish(FinishReason.TOOL_CALLS, new Usage(120, 8)));
        h.onComplete(descriptor(), new Usage(120, 8));
    }

    private void streamAnswer(ChatStreamHandler h, String answer) throws InterruptedException {
        List<String> chunks = List.of(answer.split("(?<=。）)|(?<=\\n)"));
        int tokens = 0;
        for (String piece : chunks) {
            if (piece.isBlank()) {
                continue;
            }
            byte[] bytes = piece.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            h.onEvent(new ChatEvent.ContentDelta(piece));
            tokens += bytes.length / 2;
            Thread.sleep(40); // 可视化流式节奏
        }
        Usage usage = new Usage(220, Math.max(1, tokens));
        h.onEvent(new ChatEvent.Finish(FinishReason.STOP, usage));
        h.onComplete(descriptor(), usage);
    }

    private static String lastUserText(ChatRequest req) {
        List<AgentMessage> ms = req.messages();
        for (int i = ms.size() - 1; i >= 0; i--) {
            if (ms.get(i).role() == AgentMessage.Role.USER) {
                String t = ms.get(i).safeText();
                if (t.startsWith("\n<")) {
                    continue; // 注入的伪装消息（session_context/tool_evidence/skills），跳过
                }
                int at = t.indexOf("当前用户问题:");
                return at >= 0 ? t.substring(at + "当前用户问题:".length()).trim() : t;
            }
        }
        return "";
    }

    private static String firstN(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }
}
