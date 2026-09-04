package com.hiox.agent.loop;

import java.util.List;

/**
 * 回合输入。语音在上游已完成转写（kind=TEXT + attr 标记来源），
 * 图片以公网可读/内网签名 URL 进入（配合多模态消息）。
 */
public record UserInput(
        Kind kind,
        String text,
        List<String> imageUrls,
        /** kind=CLARIFY_ANSWER 时：选中的选项 id；自由输入时为 null */
        String clarifyOptionId,
        String clientMsgId /*幂等键*/,
        /** 重新生成标记：为 true 时引擎先丢弃最后一轮问答再处理，旧回答不进入上下文 */
        boolean regenerate) {

    public enum Kind {TEXT, IMAGE, CLARIFY_ANSWER}

    public static UserInput text(String text, String clientMsgId) {
        return new UserInput(Kind.TEXT, text, List.of(), null, clientMsgId, false);
    }

    public static UserInput regenerated(String text, String clientMsgId) {
        return new UserInput(Kind.TEXT, text, List.of(), null, clientMsgId, true);
    }

    public static UserInput clarifyAnswer(String optionId, String freeText, String clientMsgId) {
        return new UserInput(Kind.CLARIFY_ANSWER, freeText, List.of(), optionId, clientMsgId, false);
    }
}
