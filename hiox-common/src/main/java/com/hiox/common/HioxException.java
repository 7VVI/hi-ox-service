package com.hiox.common;

/**
 * 统一业务异常。贯穿整个 harness：任何一层都可以抛出，
 * TurnLoop 顶层会将其翻译成 Degraded 事件而不是让进程崩溃。
 */
public class HioxException extends RuntimeException {

    private final ErrorCode errorCode;
    private final boolean retriable;

    public HioxException(ErrorCode errorCode, String detail) {
        super(errorCode + ": " + detail);
        this.errorCode = errorCode;
        this.retriable = errorCode.retriable();
    }

    public HioxException(ErrorCode errorCode, String detail, boolean retriableOverride) {
        super(errorCode + ": " + detail);
        this.errorCode = errorCode;
        this.retriable = retriableOverride;
    }

    public static HioxException of(ErrorCode code, String fmt, Object... args) {
        return new HioxException(code, args.length == 0 ? fmt : String.format(fmt, args));
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public boolean retriable() {
        return retriable;
    }
}
