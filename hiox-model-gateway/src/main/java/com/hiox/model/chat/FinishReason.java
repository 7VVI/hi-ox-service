package com.hiox.model.chat;

public enum FinishReason {
    STOP,
    LENGTH,
    TOOL_CALLS,
    CONTENT_FILTER,
    /** 流被异常截断 / 协议违规 */
    ABNORMAL
}
