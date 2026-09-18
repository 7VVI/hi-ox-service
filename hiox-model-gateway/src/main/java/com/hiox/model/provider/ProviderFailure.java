package com.hiox.model.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.hiox.common.ErrorCode;
import com.hiox.common.HioxException;
import com.hiox.common.Json;

import java.util.Locale;
import java.util.regex.Pattern;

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
        /** 请求超出上下文窗口 —— 不重试、不转移，交由引擎压缩上下文 */
        CONTEXT_OVERFLOW,
        /** 流被截断 / 协议违规 —— 无产出时换，有产出时上抛 */
        PROTOCOL_VIOLATION
    }

    private static final Pattern CONTEXT_CODE = Pattern.compile(
            "\\bcontext_(?:length|window)_exceeded\\b");
    private static final Pattern INPUT_OVERFLOW = Pattern.compile(
            "\\b(?:prompt|input)(?: is)? too long\\b"
                    + "|\\b(?:input|prompt)(?: token)? (?:length|count) (?:exceeds?|exceeded)\\b"
                    + "|\\b(?:input|prompt) tokens? (?:exceeds?|exceeded)\\b");
    private static final Pattern OUTPUT_PARAMETER = Pattern.compile(
            "\\b(?:max_tokens|max_output_tokens|max_completion_tokens)\\b");
    private static final Pattern CONTEXT_MESSAGE = Pattern.compile(
            "\\bmaximum context length\\b"
                    + "|\\bcontext (?:length|window)(?: (?:has been|is))? (?:exceeded|too (?:long|large))\\b"
                    + "|\\bexceeds? (?:the |this model's )?(?:maximum |available )?context (?:length|window)\\b"
                    + "|\\binput token limit\\b");

    private final Kind kind;

    private ProviderFailure(Kind kind, String upstreamName, String detail) {
        super(mapCode(kind), "[" + upstreamName + "] " + detail, true);
        this.kind = kind;
    }

    private static ErrorCode mapCode(Kind kind) {
        return switch (kind) {
            case CONNECT, IDLE_TIMEOUT -> ErrorCode.MODEL_TIMEOUT;
            case OVERLOAD -> ErrorCode.RATE_LIMITED;
            case AUTH_QUOTA, REQUEST_INVALID, CONTEXT_OVERFLOW, PROTOCOL_VIOLATION -> ErrorCode.INTERNAL_ERROR;
        };
    }

    /** HTTP 错误体与流内错误共用；只识别明确的上下文/输入超限，不按状态码或 token 字样猜测。 */
    public static boolean isContextOverflow(String detail) {
        if (detail == null || detail.isBlank()) {
            return false;
        }
        String trimmed = detail.stripLeading();
        if (trimmed.startsWith("{") || trimmed.startsWith("\"")) {
            try {
                JsonNode error = Json.MAPPER.readTree(detail);
                if (error.hasNonNull("error")) {
                    error = error.path("error");
                }
                if (error.isObject()) {
                    String codes = error.path("code").asText("") + " " + error.path("type").asText("");
                    if (CONTEXT_CODE.matcher(codes.toLowerCase(Locale.ROOT)).find()) {
                        return true;
                    }
                    return isContextOverflowMessage(error.path("param").asText("") + " "
                            + error.path("message").asText(""));
                }
                if (error.isTextual()) {
                    return isContextOverflowMessage(error.asText());
                }
                return false;
            } catch (Exception ignored) {
                // HTTP 错误体可能已被截断或是纯文本，仍只按明确的文本信号识别。
            }
        }
        return isContextOverflowMessage(detail);
    }

    private static boolean isContextOverflowMessage(String detail) {
        String text = detail.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (CONTEXT_CODE.matcher(text).find() || INPUT_OVERFLOW.matcher(text).find()) {
            return true;
        }
        // max_tokens 自身取值非法不等于上下文超限；实际输入+输出预算超限通常包含 requested 描述。
        if (OUTPUT_PARAMETER.matcher(text).find()
                && !text.contains("you requested") && !text.contains("your messages resulted in")) {
            return false;
        }
        return CONTEXT_MESSAGE.matcher(text).find();
    }

    /** 协议层保留完整错误体（尤其 code/type），避免仅取 message 丢失超限分类。 */
    public static ProviderFailure requestError(String upstreamName, String detail) {
        return of(isContextOverflow(detail) ? Kind.CONTEXT_OVERFLOW : Kind.REQUEST_INVALID, upstreamName, detail);
    }

    public static ProviderFailure of(Kind kind, String upstreamName, String detail) {
        return new ProviderFailure(kind, upstreamName == null ? "?" : upstreamName, detail);
    }

    public Kind kind() {
        return kind;
    }
}
