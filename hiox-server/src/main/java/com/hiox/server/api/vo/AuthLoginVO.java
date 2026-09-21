package com.hiox.server.api.vo;

/**
 * 管理台登录/当前用户返回体。
 *
 * @param name     登录名
 * @param nickname 显示名
 */
public record AuthLoginVO(String name, String nickname) {
}
