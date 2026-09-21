package com.hiox.server.api.common;

import com.hiox.common.response.ResponseHelper;
import com.hiox.common.response.Result;
import cn.dev33.satoken.exception.NotLoginException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 控制台/运维接口全局异常处理：所有 com.hiox.server.api 包下的异常在此收敛为
 * Result 错误帧，Controller 方法体不再 try/catch。
 *
 * <ul>
 *   <li>{@link ConsoleException}：业务失败，按其 status 输出（默认 400，notFound → 404）；</li>
 *   <li>{@link NotLoginException}：sa-token 未登录/会话过期 → 401（前端据此跳登录页）；</li>
 *   <li>其余 Throwable：未预期异常，500 + 通用话术，详情进日志（不外泄堆栈）。</li>
 * </ul>
 */
@RestControllerAdvice(basePackages = "com.hiox.server.api")
public class ConsoleExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ConsoleExceptionHandler.class);

    @ExceptionHandler(ConsoleException.class)
    public ResponseEntity<Result<Void>> onConsole(ConsoleException e) {
        return ResponseEntity.status(e.status())
                .body(ResponseHelper.fail(e.status() >= 500 ? Result.FAIL : e.status(), e.getMessage()));
    }

    @ExceptionHandler(NotLoginException.class)
    public ResponseEntity<Result<Void>> onNotLogin(NotLoginException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ResponseHelper.fail(401, "未登录或登录已过期"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> onUnexpected(Exception e) {
        log.error("[console] 接口未预期异常", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ResponseHelper.fail(Result.FAIL, "服务内部错误，请稍后重试"));
    }
}
