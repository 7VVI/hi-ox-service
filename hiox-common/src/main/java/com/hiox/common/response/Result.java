package com.hiox.common.response;

import java.io.Serializable;

/**
 * 统一响应体（对齐 hmoob-mini Result 规范）：{ code, msg, data }。
 *
 * <p>code = 200 成功；失败通过抛业务异常由全局异常处理器收敛，
 * 接口方法体只写 happy-path，不做 try/catch。</p>
 *
 * @param code 状态码（200 成功 / 400 业务失败 / 404 不存在 / 500 内部错误）
 * @param msg  提示信息
 * @param data 业务数据（具体 VO 类型由各接口确定）
 */
public record Result<T>(int code, String msg, T data) implements Serializable {

    public static final int SUCCESS = 200;
    public static final int FAIL = 500;
}
