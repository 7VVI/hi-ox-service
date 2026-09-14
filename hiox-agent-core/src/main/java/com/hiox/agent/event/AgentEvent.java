package com.hiox.agent.event;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.hiox.agent.dto.Attachment;
import com.hiox.agent.dto.Citation;
import com.hiox.agent.dto.ClarifyOption;

import java.util.List;

/**
 * 回合事件协议：对内是唯一的事实总线，对外映射为 SSE 帧 / rollout jsonl 行。
 * seq 由 EventChannel 统一分配在 SequencedEvent 信封上，payload 自身不携带序号。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = AgentEvent.TurnStarted.class, name = "turn.started"),
        @JsonSubTypes.Type(value = AgentEvent.DeltaText.class, name = "delta.text"),
        @JsonSubTypes.Type(value = AgentEvent.ReasoningDelta.class, name = "reasoning.delta"),
        @JsonSubTypes.Type(value = AgentEvent.LoopText.class, name = "loop.text"),
        @JsonSubTypes.Type(value = AgentEvent.ToolStatus.class, name = "tool.status"),
        @JsonSubTypes.Type(value = AgentEvent.AttachmentPushed.class, name = "attachment.pushed"),
        @JsonSubTypes.Type(value = AgentEvent.CitationListed.class, name = "citation.listed"),
        @JsonSubTypes.Type(value = AgentEvent.ClarifyRequested.class, name = "clarify.requested"),
        @JsonSubTypes.Type(value = AgentEvent.ClarifyAnswered.class, name = "clarify.answered"),
        @JsonSubTypes.Type(value = AgentEvent.UsageReported.class, name = "usage.reported"),
        @JsonSubTypes.Type(value = AgentEvent.TurnDegraded.class, name = "turn.degraded"),
        @JsonSubTypes.Type(value = AgentEvent.TurnCompleted.class, name = "turn.completed"),
})
public sealed interface AgentEvent permits
        AgentEvent.TurnStarted,
        AgentEvent.DeltaText,
        AgentEvent.ReasoningDelta,
        AgentEvent.LoopText,
        AgentEvent.ToolStatus,
        AgentEvent.AttachmentPushed,
        AgentEvent.CitationListed,
        AgentEvent.ClarifyRequested,
        AgentEvent.ClarifyAnswered,
        AgentEvent.UsageReported,
        AgentEvent.TurnDegraded,
        AgentEvent.TurnCompleted {

    record TurnStarted(String turnId) implements AgentEvent {
    }

    /**
     * 流式文本增量。占位符标记【产品:P102】按原样透出，由 AttachmentPushed 配合前端隐藏渲染。
     * 工具轮的解说词不产生本事件（引擎只回放最终纯文本轮）。
     */
    record DeltaText(String text) implements AgentEvent {
    }

    /** 思考/推理增量（模型 reasoning_content），前端按句聚合为「思考」步骤行。 */
    record ReasoningDelta(String text) implements AgentEvent {
    }

    /** 工具轮解说词（模型调用工具前的说明文字），时间线按发生顺序渲染为文本行。 */
    record LoopText(String text) implements AgentEvent {
    }

    record ToolStatus(String tool, String state, Long durationMs, String error,
                      String query, String result) implements AgentEvent {

        public ToolStatus(String tool, String state, Long durationMs, String error) {
            this(tool, state, durationMs, error, null, null);
        }
    }

    record AttachmentPushed(List<Attachment> items) implements AgentEvent {
    }

    record CitationListed(List<Citation> refs) implements AgentEvent {
    }

    /** 结构化澄清卡片：引擎挂起等待用户点选/自由输入后续轮。 */
    record ClarifyRequested(String question, List<ClarifyOption> options) implements AgentEvent {
    }

    /**
     * 澄清应答（用户点选或自由输入）：由下一轮准备阶段记录，回放可还原"问了什么 → 用户选了什么"。
     *
     * @param question    本轮澄清的问题（与 ClarifyRequested 对应）
     * @param optionId    点选选项 id（自由输入时为 null）
     * @param optionLabel 点选选项文案（自由输入时为 null）
     * @param text        用户补充的原文（无补充为 null）
     */
    record ClarifyAnswered(String question, String optionId, String optionLabel,
                           String text) implements AgentEvent {
    }

    record UsageReported(String model, int promptTokens, int completionTokens) implements AgentEvent {
    }

    /**
     * 降级通知。引擎保证"组件可以失败，回合必须闭环"——
     * Degraded 之后总是跟随一条 TurnCompleted，客户端不会悬挂。
     *
     * @param detail 底层组件失败原因（模型供应商原始错误等），面向运维/回放，不进前端话术
     */
    record TurnDegraded(String code, String userTip, String detail) implements AgentEvent {

        public TurnDegraded(String code, String userTip) {
            this(code, userTip, null);
        }
    }

    /**
     * finishReason: stop | clarify | human_handoff | degraded | timeout
     *
     * @param turnSeq 本轮在会话内的事件序号（= chat_conversation_history.turn_seq），
     *                反馈/召回用稳定轮次标识；降级等未落历史的轮次可为 null。
     */
    record TurnCompleted(String finishReason, Long turnSeq) implements AgentEvent {

        public TurnCompleted(String finishReason) {
            this(finishReason, null);
        }
    }
}
