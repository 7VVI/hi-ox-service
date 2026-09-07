package com.hiox.server.api.common;

/**
 * 控制台业务异常：携带面向用户的消息（可选附带 HTTP 状态）。
 * 接口内任何失败路径直接抛出，由 {@link ConsoleExceptionHandler} 统一转换为
 * ApiResult 错误帧——接口方法体不写 try/catch。
 */
public class ConsoleException extends RuntimeException {

    private final int status;

    public ConsoleException(String message) {
        this(message, 400);
    }

    public ConsoleException(String message, int status) {
        super(message);
        this.status = status;
    }

    /** 资源不存在（映射 404）。 */
    public static ConsoleException notFound(String what) {
        return new ConsoleException(what + " 不存在", 404);
    }

    public int status() {
        return status;
    }
}
