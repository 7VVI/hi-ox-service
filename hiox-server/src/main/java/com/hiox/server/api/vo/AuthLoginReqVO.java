package com.hiox.server.api.vo;

/**
 * 管理台登录请求体。
 *
 * @param username 登录名
 * @param password 密码（明文传输，BCrypt 比对后即弃）
 */
public record AuthLoginReqVO(String username, String password) {
}
