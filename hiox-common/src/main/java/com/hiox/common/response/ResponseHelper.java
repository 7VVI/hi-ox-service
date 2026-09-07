package com.hiox.common.response;

/**
 * 响应构造门面（对齐 hmoob-mini ResponseHelper）：接口返回值一律
 * Result&lt;具体VO&gt;，经本类构造；失败路径抛业务异常交给全局异常处理器。
 */
public final class ResponseHelper {

    private ResponseHelper() {
    }

    /** 成功（无数据，写操作用）。 */
    public static <T> Result<T> ok() {
        return new Result<>(Result.SUCCESS, "操作成功", null);
    }

    /** 成功（带数据）。 */
    public static <T> Result<T> ok(T data) {
        return new Result<>(Result.SUCCESS, "操作成功", data);
    }

    /** 成功（自定义提示 + 数据）。 */
    public static <T> Result<T> ok(String msg, T data) {
        return new Result<>(Result.SUCCESS, msg, data);
    }

    /** 失败（自定义状态码 + 消息；一般由全局异常处理器使用，接口内优先抛异常）。 */
    public static <T> Result<T> fail(int code, String msg) {
        return new Result<>(code, msg, null);
    }
}
