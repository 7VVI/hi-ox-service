package com.hiox.model.provider;

import com.hiox.common.ErrorCode;
import com.hiox.common.HioxException;

/**
 * 上游模型供应商调用失败，携带可转移性分类，供 FailoverChain 决策：
 * 立即换下一家 / 同一家退避重试一次再换 / 不换直接上抛。
 */
public final class ProviderFailure extends HioxException {

    public enum Kind {
        /** 连接建立失败 / 首包超时 —— 立即换下一家 */
        CONNECT,
        /** 流中静默超时（首包后长时间无数据）—— 若已有产出则不切换，交由上层衔接 */
        IDLE_TIMEOUT,
        /** 429 / 5xx —— 同一家退避重试一次，仍失败则换 */
        OVERLOAD,
        /** 鉴权或配额被拒 —— 换下一家 */
        AUTH_QUOTA,
        /** 请求本身非法（参数/schema 错误）—— 重试无意义，上抛 */
        REQUEST_INVALID,
        /** 流被截断 / 协议违规 —— 无产出时换，有产出时上抛 */
        PROTOCOL_VIOLATION
    }

    private final Kind kind;

    private ProviderFailure(Kind kind, String upstreamName, String detail) {
        super(mapCode(kind), "[" + upstreamName + "] " + detail, true);
        this.kind = kind;
    }

    private static ErrorCode mapCode(Kind kind) {
        return switch (kind) {
            case CONNECT, IDLE_TIMEOUT -> ErrorCode.MODEL_TIMEOUT;
            case OVERLOAD -> ErrorCode.RATE_LIMITED;
            case AUTH_QUOTA, REQUEST_INVALID, PROTOCOL_VIOLATION -> ErrorCode.INTERNAL_ERROR;
        };
    }

    public static ProviderFailure of(Kind kind, String upstreamName, String detail) {
        return new ProviderFailure(kind, upstreamName == null ? "?" : upstreamName, detail);
    }

    public Kind kind() {
        return kind;
    }
}
