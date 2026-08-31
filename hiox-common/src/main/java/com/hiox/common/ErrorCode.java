package com.hiox.common;

/**
 * 全系统稳定错误码。对外协议中只暴露 code 字符串，文案由前端/网关决定。
 */
public enum ErrorCode {

    INVALID_ARGUMENT("HX-4001", "请求参数不合法", false),
    MESSAGE_DUPLICATED("HX-4002", "消息重复提交", false),
    TURN_BUSY("HX-4003", "上一轮回复还在进行中，请稍候", false),
    RATE_LIMITED("HX-4291", "咨询过于频繁，请稍后再试", true),
    ASSET_NOT_FOUND("HX-4041", "资源不存在或已过期", false),
    CONVERSATION_NOT_FOUND("HX-4042", "会话不存在或已过期", false),
    UNSUPPORTED_ASSET("HX-4151", "不支持的文件类型", false),
    MODEL_TIMEOUT("HX-5021", "模型服务超时", true),
    MODEL_MID_STREAM_INTERRUPT("HX-5022", "回答生成中断", true),
    MODEL_ALL_CIRCUITS_OPEN("HX-5023", "模型服务暂不可用", false),
    RETRIEVAL_UNAVAILABLE("HX-5031", "知识检索暂时不可用", true),
    SEARCH_UNAVAILABLE("HX-5032", "联网搜索暂时不可用", true),
    INTERNAL_ERROR("HX-5000", "系统开小差了，请稍后再试或转人工", true);

    private final String code;
    private final String friendlyMessage;
    private final boolean retriable;

    ErrorCode(String code, String friendlyMessage, boolean retriable) {
        this.code = code;
        this.friendlyMessage = friendlyMessage;
        this.retriable = retriable;
    }

    public String code() {
        return code;
    }

    public String friendlyMessage() {
        return friendlyMessage;
    }

    public boolean retriable() {
        return retriable;
    }
}
