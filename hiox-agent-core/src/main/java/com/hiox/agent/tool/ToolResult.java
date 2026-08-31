package com.hiox.agent.tool;

import com.hiox.agent.dto.Attachment;
import com.hiox.agent.dto.Citation;

import java.util.List;

/**
 * 工具执行结果：给模型的观察文本 + 直接推送到前端的附件/引用 + 控制流信号。
 * controlFlow 非 CONTINUE 时引擎结束本轮并按语义收尾（澄清挂起 / 转人工）。
 */
public record ToolResult(
        String observation,
        List<Attachment> attachments,
        List<Citation> citations,
        ControlFlow controlFlow) {

    public enum ControlFlow {CONTINUE, END_WITH_CLARIFY, TRANSFER_HUMAN}

    public static ToolResult text(String observation) {
        return new ToolResult(observation, List.of(), List.of(), ControlFlow.CONTINUE);
    }

    public static ToolResult withAttachments(String observation, List<Attachment> attachments) {
        return new ToolResult(observation, attachments == null ? List.of() : List.copyOf(attachments),
                List.of(), ControlFlow.CONTINUE);
    }

    public static ToolResult cited(String observation, List<Citation> citations) {
        return new ToolResult(observation, List.of(),
                citations == null ? List.of() : List.copyOf(citations), ControlFlow.CONTINUE);
    }
}
