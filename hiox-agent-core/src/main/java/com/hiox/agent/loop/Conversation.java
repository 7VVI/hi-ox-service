package com.hiox.agent.loop;

import com.hiox.model.chat.AgentMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 与模型对话的消息序列（协议契约）：
 * <ul>
 *   <li>构造时一次性给定<b>稳定前缀</b>——系统提示词 → 近期历史 → 本次用户消息，
 *       此后前缀不可变；工具定义不在此列，作为请求体固定字段随每次请求下发，同为不变量；</li>
 *   <li>轮内演进只允许 {@code append}（assistant.tool_calls → tool 观察 → …），
 *       绝不前插/改写——供应商（如 DeepSeek）对消息顺序与 tool_call 配对校验严格。</li>
 * </ul>
 */
final class Conversation {

    private final List<AgentMessage> messages;

    Conversation(List<AgentMessage> stablePrefix) {
        this.messages = new ArrayList<>(stablePrefix);
    }

    void append(AgentMessage message) {
        messages.add(message);
    }

    void appendAll(List<AgentMessage> more) {
        messages.addAll(more);
    }

    /** 每次请求发出的只读快照。 */
    List<AgentMessage> snapshot() {
        return List.copyOf(messages);
    }
}
